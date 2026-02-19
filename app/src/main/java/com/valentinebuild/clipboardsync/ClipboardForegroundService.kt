package com.valentinebuild.clipboardsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log

class ClipboardForegroundService : Service() {

    override fun onCreate() {
        super.onCreate()
        startForeground(1, buildNotification())
        Log.d("ClipboardFGService", "Foreground service started")
    }

    private fun buildNotification(): Notification {
        val channelId = "clipboard_sync_channel"
        val channel = NotificationChannel(
            channelId,
            "Clipboard Sync",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Monitoring clipboard for sync"
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)

        return Notification.Builder(this, channelId)
            .setContentTitle("Clipboard Sync Active")
            .setContentText("Monitoring clipboard...")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        Log.d("ClipboardFGService", "Foreground service destroyed")
    }
}