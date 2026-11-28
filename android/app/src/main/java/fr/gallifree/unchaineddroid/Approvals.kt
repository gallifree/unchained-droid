// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

package fr.gallifree.unchaineddroid

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import fr.gallifree.unchaineddroid.bridge.NativeBridge
import org.json.JSONObject

/**
 * Asks the user to approve one sensitive tool call, with a heads-up notification that describes the
 * exact action and has Approve and Deny buttons. Rust (`Core::run`) decides when to ask and owns the
 * approval; a tap here is the only thing that can grant it.
 */
object Approvals {
    private const val CHANNEL = "approvals"
    const val EXTRA_ID = "id"
    const val EXTRA_APPROVED = "approved"

    /**
     * Called by Rust with the parts of the request ([a]): tool, reason code and detail, app, target,
     * text to type. Worded here in the user's language. Throws when the user cannot be asked, and
     * then nothing runs.
     */
    fun show(context: Context, a: JSONObject): JSONObject {
        val id = a.getString("id")
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) {
            // For the assistant, hence in English.
            error("Unchained Droid is not allowed to show notifications. Ask the user to open the Unchained Droid app and grant \"Show notifications\".")
        }
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.channel_approvals), NotificationManager.IMPORTANCE_HIGH))
        val title = context.getString(R.string.approval_title, context.named("tool_${a.getString("tool")}", a.getString("tool_title")))
        val lines = ArrayList<String>()
        lines += context.getString(R.string.approval_why, context.named("reason_${a.getString("reason_code")}", "%1\$s").format(a.optString("reason_detail")))
        if (a.optString("package").isNotEmpty()) lines += context.getString(R.string.approval_app, "${a.optString("app_label")} (${a.optString("package")})")
        if (a.optString("target").isNotEmpty()) lines += context.getString(R.string.approval_target, a.optString("target"))
        if (a.isNull("text")) {
            lines += context.getString(R.string.approval_arguments, a.optString("arguments"))
        } else {
            lines += context.getString(R.string.approval_text, a.getString("text"))
            if (a.optBoolean("submit")) lines += context.getString(R.string.approval_submit)
        }
        val text = lines.joinToString("\n")
        fun button(label: String, approved: Boolean): NotificationCompat.Action {
            val intent = Intent(context, ApprovalReceiver::class.java).putExtra(EXTRA_ID, id).putExtra(EXTRA_APPROVED, approved)
            // A distinct request code per button, or Android would hand both the same intent.
            val pending = PendingIntent.getBroadcast(context, id.hashCode() * 2 + (if (approved) 1 else 0), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            // Locked phone: the buttons only work after unlocking, so a bystander cannot approve.
            return NotificationCompat.Action.Builder(0, label, pending).setAuthenticationRequired(true).build()
        }
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text.lineSequence().first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM) // heads-up even in Do Not Disturb setups that allow alarms
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setTimeoutAfter(60_000) // same as APPROVAL_TTL in Rust
            .setOnlyAlertOnce(true)
            .addAction(button(context.getString(R.string.deny), false))
            .addAction(button(context.getString(R.string.approve), true))
            .build()
        manager.notify(id.hashCode(), notification)
        return JSONObject().put("shown", true)
    }

    /** Called by Rust when a request is cancelled or expired, and by the receiver once answered. */
    fun hide(context: Context, id: String): JSONObject {
        context.getSystemService(NotificationManager::class.java).cancel(id.hashCode())
        return JSONObject()
    }
}

/**
 * The string resource called [key], or [fallback] if there is none. For names that come from the
 * Rust side (tools, groups, reasons, statuses), which the app translates as `<prefix>_<name>`.
 */
internal fun Context.named(key: String, fallback: String): String {
    @Suppress("DiscouragedApi") val id = resources.getIdentifier(key, "string", packageName)
    return if (id != 0) getString(id) else fallback
}

/** Receives the tap on Approve or Deny and hands the decision to Rust. */
class ApprovalReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(Approvals.EXTRA_ID) ?: return
        NativeBridge.command("approval", JSONObject().put("id", id).put("approved", intent.getBooleanExtra(Approvals.EXTRA_APPROVED, false)))
        Approvals.hide(context, id)
    }
}
