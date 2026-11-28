// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

package fr.gallifree.unchaineddroid.caps

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.provider.CalendarContract
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeParseException

/** Calendar provider (READ_CALENDAR + WRITE_CALENDAR): whatever calendars are synced on the phone. */
class CalendarCap(private val app: Context) {
    private val zone get() = ZoneId.systemDefault()

    fun call(tool: String, a: JSONObject): Any = when (tool) {
        "calendar_list_calendars" -> JSONObject().put("calendars", calendars())
        "calendar_list_events" -> events(instant(a, "start"), instant(a, "end"), a.optInt("limit", 100))
        "calendar_create_event" -> create(a)
        else -> error("unknown tool $tool")
    }

    private fun calendars(): JSONArray {
        val projection = arrayOf(
            CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, CalendarContract.Calendars.ACCOUNT_NAME,
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, CalendarContract.Calendars.IS_PRIMARY,
        )
        val out = JSONArray()
        // Primary first: calendar_create_event uses the first writable one by default.
        app.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, projection, null, null, "${CalendarContract.Calendars.IS_PRIMARY} DESC")?.use { c ->
            while (c.moveToNext()) {
                out.put(
                    JSONObject().put("id", c.getLong(0)).put("name", c.getString(1) ?: "").put("account", c.getString(2) ?: "")
                        .put("writable", c.getInt(3) >= CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR).put("primary", c.getInt(4) == 1),
                )
            }
        }
        return out
    }

    private fun events(start: Instant, end: Instant, limit: Int): JSONObject {
        if (!end.isAfter(start)) error("end must be after start")
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .let { ContentUris.appendId(it, start.toEpochMilli()) }.let { ContentUris.appendId(it, end.toEpochMilli()) }.build()
        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.EVENT_LOCATION, CalendarContract.Instances.DESCRIPTION,
            CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
        )
        val events = JSONArray()
        var more = false
        app.contentResolver.query(uri, projection, null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { c ->
            while (c.moveToNext()) {
                if (events.length() == limit) {
                    more = true
                    break
                }
                val allDay = c.getInt(4) == 1
                val event = JSONObject().put("event_id", c.getLong(0)).put("title", c.getString(1) ?: "").put("all_day", allDay)
                if (allDay) {
                    // All-day events are stored as UTC midnights, with an exclusive end.
                    event.put("start", Instant.ofEpochMilli(c.getLong(2)).atZone(ZoneOffset.UTC).toLocalDate().toString())
                    event.put("end", Instant.ofEpochMilli(c.getLong(3)).atZone(ZoneOffset.UTC).toLocalDate().minusDays(1).toString())
                } else {
                    event.put("start", local(c.getLong(2))).put("end", local(c.getLong(3)))
                }
                c.getString(5)?.takeIf { it.isNotEmpty() }?.let { event.put("location", it) }
                c.getString(6)?.takeIf { it.isNotEmpty() }?.let { event.put("description", it) }
                events.put(event.put("calendar", c.getString(7) ?: ""))
            }
        }
        return JSONObject().put("events", events).put("truncated", more)
    }

    private fun create(a: JSONObject): JSONObject {
        val allDay = a.optBoolean("all_day")
        val calendarId = if (a.has("calendar_id")) a.getLong("calendar_id") else {
            val all = calendars()
            (0 until all.length()).map(all::getJSONObject).firstOrNull { it.getBoolean("writable") }?.getLong("id")
                ?: error("No writable calendar on this phone. Add an account in the calendar app.")
        }
        val (start, end) = if (allDay) {
            // The provider wants UTC midnights and an exclusive end for all-day events.
            val first = date(a, "start")
            val last = date(a, "end")
            if (last.isBefore(first)) error("end must not be before start")
            first.atStartOfDay(ZoneOffset.UTC).toInstant() to last.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()
        } else {
            val (s, e) = instant(a, "start") to instant(a, "end")
            if (!e.isAfter(s)) error("end must be after start")
            s to e
        }
        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendarId)
            put(CalendarContract.Events.TITLE, a.getString("title"))
            put(CalendarContract.Events.DTSTART, start.toEpochMilli())
            put(CalendarContract.Events.DTEND, end.toEpochMilli())
            put(CalendarContract.Events.ALL_DAY, if (allDay) 1 else 0)
            put(CalendarContract.Events.EVENT_TIMEZONE, if (allDay) "UTC" else zone.id)
            if (a.has("location")) put(CalendarContract.Events.EVENT_LOCATION, a.getString("location"))
            if (a.has("description")) put(CalendarContract.Events.DESCRIPTION, a.getString("description"))
        }
        val uri = app.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values) ?: error("The calendar refused the event (is calendar_id writable?).")
        return JSONObject().put("event_id", ContentUris.parseId(uri)).put("calendar_id", calendarId)
    }

    private fun local(millis: Long) = Instant.ofEpochMilli(millis).atZone(zone).toOffsetDateTime().toString()

    private fun date(a: JSONObject, key: String): LocalDate = try {
        LocalDate.parse(a.getString(key).take(10))
    } catch (e: DateTimeParseException) {
        error("$key: not a date: ${a.getString(key)}")
    }

    /** RFC 3339; without an offset the phone's time zone applies; a bare date means its first instant. */
    private fun instant(a: JSONObject, key: String): Instant {
        val s = a.getString(key)
        return runCatching { OffsetDateTime.parse(s).toInstant() }
            .recoverCatching { LocalDateTime.parse(s).atZone(zone).toInstant() }
            .recoverCatching { LocalDate.parse(s).atStartOfDay(zone).toInstant() }
            .getOrElse { error("$key: not an RFC 3339 date-time: $s") }
    }
}
