// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

package fr.gallifree.unchaineddroid.caps

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import fr.gallifree.unchaineddroid.bridge.open
import org.json.JSONObject

/**
 * Fallback for what Android no longer lets apps change (Wi-Fi, Bluetooth, mobile data, airplane
 * mode, NFC...): open the matching system screen and let the user act.
 */
class SettingsPanels(private val app: Context) {
    fun call(tool: String, a: JSONObject): Any {
        val panel = a.getString("panel")
        val intent = when (panel) {
            "wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "internet" -> Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
            "nfc" -> Intent(Settings.ACTION_NFC_SETTINGS)
            "airplane" -> Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS)
            "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            "sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
            "volume" -> Intent(Settings.Panel.ACTION_VOLUME)
            "display" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
            "do_not_disturb" -> Intent("android.settings.ZEN_MODE_SETTINGS") // public action without an SDK constant
            "battery_saver" -> Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)
            "default_apps" -> Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
            "app_details" -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.packageName}"))
            else -> error("unknown panel $panel")
        }
        app.open(intent)
        return JSONObject().put("opened", panel).put("note", "The screen is open on the phone; the user has to make the change.")
    }
}
