// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

package fr.gallifree.unchaineddroid.bridge

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.util.Log
import fr.gallifree.unchaineddroid.Approvals
import fr.gallifree.unchaineddroid.Permissions
import fr.gallifree.unchaineddroid.caps.Alarms
import fr.gallifree.unchaineddroid.caps.Apps
import fr.gallifree.unchaineddroid.caps.CalendarCap
import fr.gallifree.unchaineddroid.caps.Clipboard
import fr.gallifree.unchaineddroid.caps.Contacts
import fr.gallifree.unchaineddroid.caps.Device
import fr.gallifree.unchaineddroid.caps.NotificationListener
import fr.gallifree.unchaineddroid.caps.ScreenService
import fr.gallifree.unchaineddroid.caps.SettingsPanels
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Rust → Kotlin calls. Invoked through JNI (`crates/phone_android/src/jni_bridge.rs`) from the MCP
 * server thread. Rust has already checked the token, the tool switch, the argument schema, the
 * permission and the confirmation; this layer only talks to Android.
 *
 * Holds the *application* context: it outlives the settings screen.
 */
class Platform(context: Context) {
    private val app = context.applicationContext
    private val alarms = Alarms(app)
    private val apps = Apps(app)
    private val contacts = Contacts(app)
    private val calendar = CalendarCap(app)
    private val device = Device(app)
    private val clipboard = Clipboard(app)
    private val settings = SettingsPanels(app)

    /**
     * Called by Rust. [name] is a tool name (its prefix selects the module) or an internal call
     * starting with `_`. Answers `{"ok": <result>}` or `{"error": "<message>"}`: the signature must
     * stay `(String, String): String`.
     */
    fun call(name: String, args: String): String = try {
        val a = JSONObject(args)
        val result: Any = when (name.substringBefore('_')) {
            "alarm", "timer" -> alarms.call(name, a)
            "apps" -> apps.call(name, a)
            "contacts" -> contacts.call(name, a)
            "calendar" -> calendar.call(name, a)
            "device" -> device.call(name, a)
            "clipboard" -> clipboard.call(name, a)
            "notifications" -> NotificationListener.list(app, a)
            "settings" -> settings.call(name, a)
            "screen" -> ScreenService.call(name, a)
            else -> when (name) {
                "_permissions" -> JSONObject(Permissions.status(app) as Map<*, *>)
                "_screen_context" -> ScreenService.context(a.getString("tool"), a.getJSONObject("args"))
                "_approval_show" -> Approvals.show(app, a.getString("id"), a.getString("title"), a.getString("text"))
                "_approval_hide" -> Approvals.hide(app, a.getString("id"))
                "_http_post" -> httpPostJson(a.getString("url"), a.getString("body"))
                else -> error("no Android module for $name")
            }
        }
        JSONObject().put("ok", result).toString()
    } catch (e: Exception) {
        Log.w(TAG, "$name failed", e)
        JSONObject().put("error", e.message ?: e.toString()).toString()
    }

    /** POSTs JSON (tunnel registration) and returns the response body. */
    private fun httpPostJson(url: String, body: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.connectTimeout = 10_000
            c.readTimeout = 15_000
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) error("HTTP $code: $text") // Rust matches on the "HTTP 401" prefix
            return text
        } finally {
            c.disconnect()
        }
    }

    companion object {
        const val TAG = "UnchainedDroid"
    }
}

/** Opens a screen from the background service (allowed thanks to "Display over other apps"). */
internal fun Context.open(intent: Intent) {
    try {
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: ActivityNotFoundException) {
        error("No app on this phone handles this action (${intent.action}).")
    }
}
