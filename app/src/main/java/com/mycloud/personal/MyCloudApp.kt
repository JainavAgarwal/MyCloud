package com.mycloud.personal

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import androidx.core.content.getSystemService
import kotlinx.coroutines.launch

class MyCloudApp : Application() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        com.mycloud.personal.telemetry.Telemetry.init(this)
        com.mycloud.personal.telemetry.Telemetry.log("app.process_start")

        // Load persisted folder sources and populate repository for the LAN server.
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            val sources = com.mycloud.personal.data.FolderSourceStore.load(this@MyCloudApp)
            com.mycloud.personal.data.TransferRepository.setFolderSources(sources)
            // Also warm the trusted-devices list so the Settings screen shows
            // entries immediately and PinAuth.validate() can hit the cache.
            com.mycloud.personal.data.TrustedDeviceStore.load(this@MyCloudApp)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "File Transfer",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the local file transfer server running"
                setShowBadge(false)
            }
            getSystemService<NotificationManager>()?.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_ID = "mycloud_server_channel"
    }
}
