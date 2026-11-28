// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

package fr.gallifree.unchaineddroid

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import fr.gallifree.unchaineddroid.caps.NotificationListener
import fr.gallifree.unchaineddroid.caps.ScreenService

/**
 * The Android permissions the tools depend on. The keys are the ones the Rust tool registry
 * (`crates/phone_mcp/src/tools.rs`) names in `permission`.
 */
object Permissions {
    class Item(val key: String, val label: String, val why: String, val runtime: List<String> = emptyList())

    val items = listOf(
        Item("overlay", "Display over other apps", "Lets the server open apps, alarms and settings screens while it runs in the background. Nothing is drawn over other apps."),
        Item("contacts", "Contacts", "Search and read contacts.", listOf(Manifest.permission.READ_CONTACTS)),
        Item("calendar", "Calendar", "List and create events.", listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)),
        Item("notification_listener", "Notification access", "List the notifications currently shown."),
        Item("accessibility", "Accessibility service", "Read the screen and tap, type and swipe in any app (screen tools). Only used while screen control is on."),
        Item("post_notifications", "Show notifications", "Needed to ask for your approval: sensitive actions are refused without it. Also shows the \"server running\" notification.", listOf(Manifest.permission.POST_NOTIFICATIONS)),
    )

    fun status(context: Context): Map<String, Boolean> = items.associate { item ->
        item.key to when (item.key) {
            "overlay" -> Settings.canDrawOverlays(context)
            "accessibility" -> Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
                .split(':').any { ComponentName.unflattenFromString(it) == ComponentName(context, ScreenService::class.java) }
            "notification_listener" -> context.getSystemService(NotificationManager::class.java)
                .isNotificationListenerAccessGranted(ComponentName(context, NotificationListener::class.java))
            else -> item.runtime.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        }
    }

    /** Shows the system dialog or settings screen where the user grants [item]. */
    fun grant(activity: Activity, item: Item) {
        val uri = Uri.parse("package:${activity.packageName}")
        when (item.key) {
            "overlay" -> activity.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, uri))
            // Android has no direct link to one service: the user picks Unchained Droid under "Installed apps".
            "accessibility" -> activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            "notification_listener" -> activity.startActivity(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                    Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, ComponentName(activity, NotificationListener::class.java).flattenToString(),
                ),
            )
            else -> activity.requestPermissions(item.runtime.toTypedArray(), items.indexOf(item))
        }
    }

    /** After two refusals Android stops showing the dialog: send the user to the app's settings page instead. */
    fun onDenied(activity: Activity, requestCode: Int) {
        val item = items.getOrNull(requestCode) ?: return
        if (item.runtime.none { activity.shouldShowRequestPermissionRationale(it) }) {
            activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}")))
        }
    }
}
