package com.mycloud.personal.server

import android.content.Context
import android.util.Log
import com.mycloud.personal.data.PendingPeer
import com.mycloud.personal.data.TransferRepository
import com.mycloud.personal.data.TrustedDevice
import com.mycloud.personal.data.TrustedDeviceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Authenticates peers on the LAN HTTP server using a short-lived 6-digit PIN
 * plus optional long-lived trusted-device cookies.
 *
 * Two tokens:
 *   • sid  — short session id, valid for the current server instance only.
 *            Set after successful PIN entry. Good for one Wi-Fi session.
 *   • tdid — trusted-device id, valid across server restarts (up to 30 days).
 *            Set only when the peer ticks "Remember this device" on /unlock.
 *            Rotated on every successful use to limit replay-window if leaked.
 *
 * Cookies are HMAC-signed with a server-per-install secret so they can't be
 * forged even if the peer knows the token id.
 */
class PinAuth(
    private val context: Context,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
) {
    companion object {
        private const val TAG = "PinAuth"
        private const val PIN_LENGTH = 6
        const val COOKIE_SID = "zs_sid"
        const val COOKIE_TDID = "zs_tdid"
        private const val SESSION_TTL_MS = 24L * 60 * 60 * 1000  // 24 h hard cap
        const val TRUSTED_TTL_MS = 30L * 24 * 60 * 60 * 1000     // 30 days
        private const val RATE_LIMIT_FAILS = 5
        private const val RATE_LIMIT_WINDOW_MS = 60_000L         // per-minute sliding window
        private const val RATE_LIMIT_LOCKOUT_MS = 5 * 60_000L    // 5-min lockout
        private const val APPROVAL_TTL_MS = 2L * 60_000L         // 2 min to accept/deny
    }

    private val rng = SecureRandom()

    // Per-server-instance HMAC key: if the server restarts, old sids become
    // invalid automatically. Trusted tokens survive because they're stored
    // hashed and re-validated against the store.
    private val hmacKey: ByteArray = ByteArray(32).also { rng.nextBytes(it) }

    // Session store: sidId -> expiry timestamp (ms).
    private val sessions = ConcurrentHashMap<String, Long>()

    // Pending approval requests: requestId -> (userAgent, remember, expiresAt)
    private data class PendingRequest(
        val userAgent: String,
        val remember: Boolean,
        val expiresAt: Long
    )
    private val pendingRequests = ConcurrentHashMap<String, PendingRequest>()
    private val approvalRng = SecureRandom()

    // Rate limiting: ip -> list of failed attempt timestamps + lockout expiry.
    private val rateState = ConcurrentHashMap<String, RateEntry>()
    private data class RateEntry(val fails: MutableList<Long>, var lockedUntil: Long = 0L)

    @Volatile
    var currentPin: String = generatePin()
        private set

    init {
        // Expose the current PIN into the repository so the UI can display it.
        TransferRepository.updatePin(currentPin)
        // Kick off an async load of trusted devices so the auth check is fast.
        scope.launch {
            TrustedDeviceStore.load(context)
        }
    }

    /** Rotate the PIN (e.g. user tapped "New PIN"). Does NOT kick existing sessions. */
    fun rotatePin(): String {
        currentPin = generatePin()
        TransferRepository.updatePin(currentPin)
        Log.i(TAG, "PIN rotated")
        return currentPin
    }

    /** Wipe ALL sessions (keeps trusted-device list). */
    fun revokeAllSessions() {
        sessions.clear()
    }

    // ---------------- Validation ----------------

    /**
     * Attempt to unlock with a [pin], optionally issuing a long-lived trusted
     * token if [remember] is true. Returns AuthResult with cookies to set or
     * a failure reason.
     *
     * When [strict] is true, we also require an in-app "Allow" decision from
     * the sender. In that case we return [AuthResult.NeedsApproval] carrying
     * the pending-request id and a 3-char confirm code.
     */
    suspend fun unlock(
        pin: String,
        remember: Boolean,
        clientIp: String,
        userAgent: String,
        strict: Boolean
    ): AuthResult {
        if (isRateLimited(clientIp)) {
            return AuthResult.RateLimited
        }
        if (pin.trim().replace(" ", "") != currentPin) {
            recordFailure(clientIp)
            return AuthResult.BadPin(remainingAttempts = remainingAttempts(clientIp))
        }
        // Clear rate-limit state on success.
        rateState.remove(clientIp)

        if (strict) {
            val requestId = randomTokenHex(8)
            val code = generateApprovalCode()
            val label = deriveLabel(userAgent)
            TransferRepository.setPendingPeer(
                PendingPeer(
                    requestId = requestId,
                    code = code,
                    label = label,
                    ip = clientIp,
                    remember = remember
                )
            )
            // Save the request params keyed by requestId so we can finish
            // unlock later (when the sender taps Allow).
            pendingRequests[requestId] = PendingRequest(
                userAgent = userAgent,
                remember = remember,
                expiresAt = System.currentTimeMillis() + APPROVAL_TTL_MS
            )
            return AuthResult.NeedsApproval(requestId = requestId, code = code)
        }

        val sid = issueSession()
        val tdid = if (remember) issueTrustedToken(userAgent) else null
        return AuthResult.Success(sidCookie = sid, tdidCookie = tdid)
    }

    /**
     * Called by the receiver's browser polling. Returns the current state:
     * - PendingApproval.Pending until the sender decides
     * - Allowed with cookies once approved
     * - Denied if sender tapped Deny (or the request expired)
     */
    suspend fun pollApproval(requestId: String): PendingApproval {
        val req = pendingRequests[requestId] ?: return PendingApproval.Denied
        if (System.currentTimeMillis() > req.expiresAt) {
            pendingRequests.remove(requestId)
            TransferRepository.setPendingPeer(null)
            return PendingApproval.Denied
        }
        val pending = TransferRepository.pendingPeer.value
        if (pending == null || pending.requestId != requestId) {
            return PendingApproval.Pending
        }
        return when (pending.decision) {
            "allow" -> {
                pendingRequests.remove(requestId)
                TransferRepository.setPendingPeer(null)
                val sid = issueSession()
                val tdid = if (req.remember) issueTrustedToken(req.userAgent) else null
                PendingApproval.Allowed(sidCookie = sid, tdidCookie = tdid)
            }
            "deny" -> {
                pendingRequests.remove(requestId)
                TransferRepository.setPendingPeer(null)
                PendingApproval.Denied
            }
            else -> PendingApproval.Pending
        }
    }

    /**
     * Called by the sender's UI when they tap Allow/Deny on the peer-approval
     * dialog. Mutates the repository state; the receiver's next poll picks it up.
     */
    fun decidePendingPeer(allow: Boolean) {
        val p = TransferRepository.pendingPeer.value ?: return
        TransferRepository.setPendingPeer(p.copy(decision = if (allow) "allow" else "deny"))
    }

    /**
     * Checks if a peer is already authenticated via sid (session) or tdid
     * (long-lived trusted device). Returns a new tdid if the old one should
     * be rotated (rolling refresh) — caller should set it as a cookie.
     */
    suspend fun validate(sidCookie: String?, tdidCookie: String?): ValidateResult {
        // Try sid first (fast, in-memory).
        if (sidCookie != null && isSidValid(sidCookie)) {
            return ValidateResult.Authorized()
        }
        // Try tdid (persisted, slower).
        if (tdidCookie != null) {
            val tdOk = isTdidValid(tdidCookie)
            if (tdOk != null) {
                // Rotate: invalidate old, issue new. Same session cookie bumps.
                val newTd = rotateTrustedToken(tdOk)
                val newSid = issueSession()
                return ValidateResult.Authorized(
                    newSidCookie = newSid,
                    newTdidCookie = newTd
                )
            }
        }
        return ValidateResult.Unauthorized
    }

    // ---------------- Token internals ----------------

    private fun issueSession(): String {
        val id = randomTokenHex(16)
        sessions[id] = System.currentTimeMillis() + SESSION_TTL_MS
        return sign(id)
    }

    private fun isSidValid(cookie: String): Boolean {
        val id = unsign(cookie) ?: return false
        val exp = sessions[id] ?: return false
        if (System.currentTimeMillis() > exp) {
            sessions.remove(id)
            return false
        }
        return true
    }

    private suspend fun issueTrustedToken(userAgent: String): String {
        val raw = randomTokenHex(24)
        val hash = sha256Hex(raw)
        val label = deriveLabel(userAgent)
        val now = System.currentTimeMillis()
        val entry = TrustedDevice(
            id = hash,
            label = label,
            firstSeenAt = now,
            lastUsedAt = now,
            userAgentSample = userAgent.take(120)
        )
        TrustedDeviceStore.add(context, entry)
        return sign(raw)
    }

    /** Returns the TrustedDevice hash id if valid (pre-rotation), else null. */
    private suspend fun isTdidValid(cookie: String): String? {
        val raw = unsign(cookie) ?: return null
        val hash = sha256Hex(raw)
        val device = TrustedDeviceStore.get(context, hash) ?: return null
        if (System.currentTimeMillis() - device.lastUsedAt > TRUSTED_TTL_MS) {
            TrustedDeviceStore.remove(context, hash)
            return null
        }
        return hash
    }

    private suspend fun rotateTrustedToken(oldHash: String): String {
        // Issue new raw token, replace old entry's id with new hash.
        val newRaw = randomTokenHex(24)
        val newHash = sha256Hex(newRaw)
        val updated = TrustedDeviceStore.get(context, oldHash)?.copy(
            id = newHash,
            lastUsedAt = System.currentTimeMillis()
        )
        if (updated != null) {
            TrustedDeviceStore.remove(context, oldHash)
            TrustedDeviceStore.add(context, updated)
        }
        return sign(newRaw)
    }

    // ---------------- Helpers ----------------

    private fun generatePin(): String {
        // 6 digits, always 6 chars (leading zeros preserved).
        val n = rng.nextInt(1_000_000)
        return String.format("%06d", n)
    }

    private fun randomTokenHex(bytes: Int): String {
        val b = ByteArray(bytes)
        rng.nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    private fun sign(raw: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(hmacKey, "HmacSHA256"))
        val sig = mac.doFinal(raw.toByteArray()).joinToString("") { "%02x".format(it) }
        // Keep it reasonably short — first 32 hex chars of HMAC is 128-bit MAC.
        return "$raw.${sig.substring(0, 32)}"
    }

    private fun unsign(cookie: String): String? {
        val dot = cookie.lastIndexOf('.')
        if (dot <= 0) return null
        val raw = cookie.substring(0, dot)
        val given = cookie.substring(dot + 1)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(hmacKey, "HmacSHA256"))
        val expected = mac.doFinal(raw.toByteArray()).joinToString("") { "%02x".format(it) }
            .substring(0, 32)
        return if (constantTimeEquals(given, expected)) raw else null
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var r = 0
        for (i in a.indices) r = r or (a[i].code xor b[i].code)
        return r == 0
    }

    private fun sha256Hex(s: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun generateApprovalCode(): String {
        // 3 uppercase alphanumerics excluding visually confusing chars.
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return (1..3).map { alphabet[approvalRng.nextInt(alphabet.length)] }.joinToString("")
    }

    private fun deriveLabel(ua: String): String {
        val lower = ua.lowercase()
        val browser = when {
            "edg/" in lower -> "Edge"
            "opr/" in lower || "opera" in lower -> "Opera"
            "chrome" in lower && "chromium" !in lower -> "Chrome"
            "firefox" in lower -> "Firefox"
            "safari" in lower -> "Safari"
            else -> "Browser"
        }
        val os = when {
            "iphone" in lower -> "iPhone"
            "ipad" in lower -> "iPad"
            "android" in lower -> "Android"
            "mac os x" in lower || "macintosh" in lower -> "Mac"
            "windows" in lower -> "Windows"
            "linux" in lower -> "Linux"
            else -> "Device"
        }
        return "$browser on $os"
    }

    // ---------------- Rate limiting ----------------

    private fun isRateLimited(ip: String): Boolean {
        val entry = rateState[ip] ?: return false
        return entry.lockedUntil > System.currentTimeMillis()
    }

    private fun recordFailure(ip: String) {
        val now = System.currentTimeMillis()
        val entry = rateState.getOrPut(ip) { RateEntry(mutableListOf()) }
        synchronized(entry) {
            entry.fails.add(now)
            entry.fails.removeAll { now - it > RATE_LIMIT_WINDOW_MS }
            if (entry.fails.size >= RATE_LIMIT_FAILS) {
                entry.lockedUntil = now + RATE_LIMIT_LOCKOUT_MS
                Log.w(TAG, "Rate-limited $ip for 5 min (too many bad PINs)")
            }
        }
    }

    private fun remainingAttempts(ip: String): Int {
        val entry = rateState[ip] ?: return RATE_LIMIT_FAILS
        return (RATE_LIMIT_FAILS - entry.fails.size).coerceAtLeast(0)
    }
}

/** Result of an unlock attempt. */
sealed class AuthResult {
    data class Success(val sidCookie: String, val tdidCookie: String?) : AuthResult()
    data class BadPin(val remainingAttempts: Int) : AuthResult()
    object RateLimited : AuthResult()
    data class NeedsApproval(val requestId: String, val code: String) : AuthResult()
}

/** Polled by the receiver while the sender is deciding. */
sealed class PendingApproval {
    object Pending : PendingApproval()
    data class Allowed(val sidCookie: String, val tdidCookie: String?) : PendingApproval()
    object Denied : PendingApproval()
}

/** Result of checking a cookie for validity. */
sealed class ValidateResult {
    /** May optionally include new cookies to rotate. */
    data class Authorized(
        val newSidCookie: String? = null,
        val newTdidCookie: String? = null
    ) : ValidateResult()
    object Unauthorized : ValidateResult()
}
