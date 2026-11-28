// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

package fr.gallifree.unchaineddroid.caps

import android.app.Notification
import android.content.Context
import android.service.notification.NotificationListenerService
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

/**
 * Bound by Android once the user grants "Notification access". Only used to read the current
 * notifications on request: nothing is stored, dismissed or answered.
 */
class NotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        instance = this
    }

    override fun onListenerDisconnected() {
        instance = null
    }

    companion object {
        @Volatile private var instance: NotificationListener? = null

        fun list(app: Context, a: JSONObject): JSONObject {
            val listener = instance ?: error("The notification listener is not connected yet. If access was just granted, retry in a few seconds.")
            val only = a.optString("package")
            val pm = app.packageManager
            val out = JSONArray()
            for (sbn in listener.activeNotifications.sortedByDescending { it.postTime }) {
                val n = sbn.notification
                // Group summaries only repeat their children.
                if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) continue
                if (only.isNotEmpty() && sbn.packageName != only) continue
                val text = n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: n.extras.getCharSequence(Notification.EXTRA_TEXT)
                out.put(
                    JSONObject()
                        .put("package", sbn.packageName)
                        .put("app", runCatching { pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString() }.getOrDefault(sbn.packageName))
                        .put("title", n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: "")
                        .put("text", text?.toString() ?: "")
                        .put("time", Instant.ofEpochMilli(sbn.postTime).atZone(ZoneId.systemDefault()).toOffsetDateTime().toString())
                        .put("ongoing", sbn.isOngoing)
                        .put("category", n.category ?: JSONObject.NULL),
                )
            }
            return JSONObject().put("notifications", out)
        }
    }
}
