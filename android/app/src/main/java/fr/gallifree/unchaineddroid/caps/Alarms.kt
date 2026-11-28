// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

package fr.gallifree.unchaineddroid.caps

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import fr.gallifree.unchaineddroid.bridge.open
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.util.Calendar

/**
 * Alarms and timers through the public AlarmClock intents, handled by the phone's clock app.
 * These intents return nothing, so results only say that the request was sent.
 */
class Alarms(private val app: Context) {
    fun call(tool: String, a: JSONObject): Any = when (tool) {
        "alarm_create" -> {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, a.getInt("hour"))
                .putExtra(AlarmClock.EXTRA_MINUTES, a.getInt("minute"))
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            if (a.has("label")) intent.putExtra(AlarmClock.EXTRA_MESSAGE, a.getString("label"))
            if (a.has("vibrate")) intent.putExtra(AlarmClock.EXTRA_VIBRATE, a.getBoolean("vibrate"))
            a.optJSONArray("days")?.let { days ->
                intent.putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, ArrayList((0 until days.length()).map { DAYS.getValue(days.getString(it)) }))
            }
            app.open(intent)
            sent()
        }
        "alarm_list" -> {
            if (a.optBoolean("open_clock_app")) app.open(Intent(AlarmClock.ACTION_SHOW_ALARMS))
            val next = app.getSystemService(AlarmManager::class.java).nextAlarmClock
            JSONObject()
                .put("next_alarm", next?.let { Instant.ofEpochMilli(it.triggerTime).atZone(ZoneId.systemDefault()).toOffsetDateTime().toString() } ?: JSONObject.NULL)
                .put("note", "Android only exposes the next alarm. open_clock_app=true shows the full list on the phone.")
        }
        "alarm_dismiss" -> {
            val intent = Intent(AlarmClock.ACTION_DISMISS_ALARM)
            when (a.optString("which", "next")) {
                "all" -> intent.putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_ALL)
                "time" -> {
                    if (!a.has("hour")) error("which=time needs hour (and minute)")
                    val hour = a.getInt("hour")
                    intent.putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_TIME)
                        .putExtra(AlarmClock.EXTRA_HOUR, hour)
                        .putExtra(AlarmClock.EXTRA_MINUTES, a.optInt("minute"))
                        // Clock apps read the hour as 12-hour unless told which half of the day.
                        .putExtra(AlarmClock.EXTRA_IS_PM, hour >= 12)
                }
                "label" -> {
                    if (!a.has("label")) error("which=label needs label")
                    intent.putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_LABEL)
                        .putExtra(AlarmClock.EXTRA_MESSAGE, a.getString("label"))
                }
                else -> intent.putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_NEXT)
            }
            app.open(intent)
            sent()
        }
        "timer_create" -> {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, a.getInt("seconds"))
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            if (a.has("label")) intent.putExtra(AlarmClock.EXTRA_MESSAGE, a.getString("label"))
            app.open(intent)
            sent()
        }
        "timer_dismiss" -> {
            app.open(Intent(AlarmClock.ACTION_DISMISS_TIMER))
            sent()
        }
        else -> error("unknown tool $tool")
    }

    private fun sent() = JSONObject()
        .put("sent_to_clock_app", true)
        .put("note", "The clock app does not report back. If the phone is locked, it may act only once unlocked.")

    private companion object {
        val DAYS = mapOf(
            "mon" to Calendar.MONDAY, "tue" to Calendar.TUESDAY, "wed" to Calendar.WEDNESDAY, "thu" to Calendar.THURSDAY,
            "fri" to Calendar.FRIDAY, "sat" to Calendar.SATURDAY, "sun" to Calendar.SUNDAY,
        )
    }
}
