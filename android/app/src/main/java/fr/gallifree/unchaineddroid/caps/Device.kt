// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

package fr.gallifree.unchaineddroid.caps

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.BatteryManager
import org.json.JSONObject

/** Battery, flashlight, volume and ringer mode. No permission needed. */
class Device(private val app: Context) {
    private val audio = app.getSystemService(AudioManager::class.java)

    fun call(tool: String, a: JSONObject): Any = when (tool) {
        "device_battery" -> battery()
        "device_flashlight" -> {
            val on = a.getBoolean("on")
            val cameras = app.getSystemService(CameraManager::class.java)
            val id = cameras.cameraIdList.firstOrNull { cameras.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
                ?: error("This phone has no flashlight.")
            cameras.setTorchMode(id, on)
            JSONObject().put("on", on)
        }
        "device_get_volume" -> volume()
        "device_set_volume" -> {
            val stream = STREAMS.getValue(a.getString("stream"))
            val level = a.getInt("level")
            val range = audio.getStreamMinVolume(stream)..audio.getStreamMaxVolume(stream)
            if (level !in range) error("level must be between ${range.first} and ${range.last} for ${a.getString("stream")}")
            dnd { audio.setStreamVolume(stream, level, 0) }
            volume()
        }
        "device_set_ringer_mode" -> {
            dnd { audio.ringerMode = RINGER.entries.first { it.value == a.getString("mode") }.key }
            volume()
        }
        else -> error("unknown tool $tool")
    }

    private fun battery(): JSONObject {
        val manager = app.getSystemService(BatteryManager::class.java)
        // Sticky broadcast: returns the last known state without registering a receiver.
        val sticky = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = when (sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)) {
            BatteryManager.BATTERY_PLUGGED_AC -> "ac"
            BatteryManager.BATTERY_PLUGGED_USB -> "usb"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
            BatteryManager.BATTERY_PLUGGED_DOCK -> "dock"
            else -> "none"
        }
        val full = sticky?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) == BatteryManager.BATTERY_STATUS_FULL
        return JSONObject()
            .put("level_percent", manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
            .put("charging", manager.isCharging)
            .put("full", full)
            .put("power_source", plugged)
    }

    private fun volume(): JSONObject {
        val streams = JSONObject()
        for ((name, stream) in STREAMS) {
            streams.put(name, JSONObject().put("level", audio.getStreamVolume(stream)).put("min", audio.getStreamMinVolume(stream)).put("max", audio.getStreamMaxVolume(stream)))
        }
        return JSONObject().put("ringer_mode", RINGER[audio.ringerMode] ?: "unknown").put("streams", streams)
    }

    /** Android refuses audio changes that would switch Do Not Disturb on or off without "Do Not Disturb access". */
    private fun dnd(change: () -> Unit) = try {
        change()
    } catch (e: SecurityException) {
        error("Android refused: this change would toggle Do Not Disturb, which needs 'Do Not Disturb access'. Use settings_open with panel=sound and let the user do it.")
    }

    private companion object {
        val STREAMS = mapOf(
            "music" to AudioManager.STREAM_MUSIC, "ring" to AudioManager.STREAM_RING, "notification" to AudioManager.STREAM_NOTIFICATION,
            "alarm" to AudioManager.STREAM_ALARM, "call" to AudioManager.STREAM_VOICE_CALL, "system" to AudioManager.STREAM_SYSTEM,
        )
        val RINGER = mapOf(
            AudioManager.RINGER_MODE_NORMAL to "normal", AudioManager.RINGER_MODE_VIBRATE to "vibrate", AudioManager.RINGER_MODE_SILENT to "silent",
        )
    }
}
