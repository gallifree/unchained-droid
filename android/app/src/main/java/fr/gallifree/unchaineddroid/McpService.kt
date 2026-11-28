// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

package fr.gallifree.unchaineddroid

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import fr.gallifree.unchaineddroid.bridge.NativeBridge

/**
 * Runs the MCP server for as long as it exists. A foreground service keeps the process alive and
 * unfrozen in the background (Samsung's FreecessController suspends other processes within seconds),
 * and its persistent notification tells the user the phone can be controlled.
 */
class McpService : Service() {
    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(CHANNEL_ID, "MCP server", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shown while AI assistants can reach this phone"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        startForeground(NOTIFICATION_ID, buildNotification())
        NativeBridge.command("start")
    }

    // Sticky: Android restarts the service (and so the server) after killing the process.
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        NativeBridge.command("stop")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("MCP server running: AI assistants can use this phone")
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .setSilent(true)
            .setOngoing(true)
            .build()

    private companion object {
        const val CHANNEL_ID = "mcp_server"
        const val NOTIFICATION_ID = 1
    }
}
