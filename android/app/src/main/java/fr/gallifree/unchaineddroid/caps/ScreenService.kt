// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

package fr.gallifree.unchaineddroid.caps

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.app.NotificationCompat
import fr.gallifree.unchaineddroid.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Screen reading and control for the `screen_*` tools, for tasks no structured tool covers.
 * Android binds this service once the user enables it in Settings > Accessibility.
 *
 * Rust decides whether a call may run (master switch, sensitive apps, password fields, this app's
 * own screen), using [context]; this class only talks to Android. It reacts to no event.
 */
class ScreenService : AccessibilityService() {
    /** Nodes of the last screen_read; a node's id is its index. */
    private var nodes = emptyList<AccessibilityNodeInfo>()
    private val handler = Handler(Looper.getMainLooper())
    private val hideNotice = Runnable { getSystemService(NotificationManager::class.java).cancel(NOTICE_ID) }

    override fun onServiceConnected() {
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    private fun run(tool: String, a: JSONObject): JSONObject {
        notice(tool)
        return when (tool) {
            "screen_read" -> read()
            "screen_screenshot" -> screenshot(a.optInt("max_size", 1024), a.optString("format", "jpeg"))
            "screen_tap" -> tap(a)
            "screen_type" -> type(a)
            "screen_scroll" -> {
                val node = node(a) ?: find(root()) { it.isScrollable } ?: error("Nothing on screen can be scrolled. Use screen_swipe.")
                val forward = a.getString("direction") == "forward"
                // false at the end of the list.
                JSONObject().put("scrolled", node.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
            }
            "screen_swipe" -> {
                val path = Path().apply {
                    moveTo(a.getInt("x1").toFloat(), a.getInt("y1").toFloat())
                    lineTo(a.getInt("x2").toFloat(), a.getInt("y2").toFloat())
                }
                gesture(path, a.optLong("duration_ms", 300))
                JSONObject().put("swiped", true)
            }
            "screen_global_action" -> {
                val action = a.getString("action")
                JSONObject().put("done", performGlobalAction(GLOBAL.getValue(action))).put("action", action)
            }
            "screen_wait" -> waitFor(a)
            else -> error("unknown tool $tool")
        }
    }

    private fun root(): AccessibilityNodeInfo = rootInActiveWindow ?: error("There is no window to read: the screen is off or locked.")

    // ---- Reading ----

    private fun read(): JSONObject {
        val root = root()
        val kept = ArrayList<AccessibilityNodeInfo>()
        val out = JSONArray()
        var truncated = false
        val bounds = Rect()
        fun walk(n: AccessibilityNodeInfo) {
            if (!n.isVisibleToUser) return
            if (kept.size >= MAX_NODES) {
                truncated = true
                return
            }
            // Never the content of a password field, not even its dots.
            val text = if (n.isPassword) "" else n.text?.toString().orEmpty().take(MAX_TEXT)
            val description = n.contentDescription?.toString().orEmpty().take(MAX_TEXT)
            val flags = listOfNotNull(
                "clickable".takeIf { n.isClickable }, "editable".takeIf { n.isEditable }, "scrollable".takeIf { n.isScrollable },
                "checkable".takeIf { n.isCheckable }, @Suppress("DEPRECATION") "checked".takeIf { n.isChecked },
                "focused".takeIf { n.isFocused }, "password".takeIf { n.isPassword },
            )
            // Layout containers with nothing to show or do only cost tokens.
            if (text.isNotEmpty() || description.isNotEmpty() || flags.isNotEmpty()) {
                n.getBoundsInScreen(bounds)
                val node = JSONObject().put("id", kept.size).put("class", n.className?.toString().orEmpty().substringAfterLast('.'))
                if (text.isNotEmpty()) node.put("text", text)
                if (description.isNotEmpty()) node.put("description", description)
                n.hintText?.takeIf { text.isEmpty() && it.isNotEmpty() }?.let { node.put("hint", it.toString().take(MAX_TEXT)) }
                n.viewIdResourceName?.let { node.put("view_id", it.substringAfter(":id/")) }
                node.put("bounds", JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)))
                if (flags.isNotEmpty()) node.put("flags", JSONArray(flags))
                kept.add(n)
                out.put(node)
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it) }
        }
        walk(root)
        nodes = kept
        return JSONObject().put("package", root.packageName?.toString().orEmpty()).put("nodes", out).put("truncated", truncated)
    }

    /** The node an action names, checked to be still on screen; null when the call names none. */
    private fun node(a: JSONObject): AccessibilityNodeInfo? {
        if (!a.has("node")) return null
        val id = a.getInt("node")
        val node = nodes.getOrNull(id)
        // refresh() fails once the view is gone; the window check catches a new screen that reuses views.
        if (node == null || !node.refresh() || !node.isVisibleToUser || node.windowId != rootInActiveWindow?.windowId) {
            error("The screen changed since the last screen_read: node $id is no longer there. Call screen_read again.")
        }
        return node
    }

    private fun find(n: AccessibilityNodeInfo, match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (!n.isVisibleToUser) return null
        if (match(n)) return n
        for (i in 0 until n.childCount) n.getChild(i)?.let { find(it, match) }?.let { return it }
        return null
    }

    private fun waitFor(a: JSONObject): JSONObject {
        val text = a.optString("text")
        val viewId = a.optString("view_id")
        if (text.isEmpty() && viewId.isEmpty()) error("Give text or view_id.")
        val start = System.currentTimeMillis()
        val deadline = start + a.optLong("timeout_ms", 5000)
        while (true) {
            val found = rootInActiveWindow?.let { root ->
                find(root) { n ->
                    (text.isEmpty() || (!n.isPassword && n.text?.contains(text, ignoreCase = true) == true) || n.contentDescription?.contains(text, ignoreCase = true) == true) &&
                        (viewId.isEmpty() || n.viewIdResourceName?.substringAfter(":id/") == viewId)
                }
            } != null
            if (found || System.currentTimeMillis() >= deadline) {
                return JSONObject().put("found", found).put("waited_ms", System.currentTimeMillis() - start)
            }
            Thread.sleep(250)
        }
    }

    private fun screenshot(maxSize: Int, format: String): JSONObject {
        val result = CompletableFuture<Bitmap>()
        // shortcut: always the main display; pass the active window's display id to capture the cover screen of a folded phone.
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(screenshot: ScreenshotResult) {
                // Hardware bitmaps cannot be scaled or compressed: copy before releasing the buffer.
                val copy = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                screenshot.hardwareBuffer.close()
                if (copy != null) result.complete(copy) else result.completeExceptionally(IllegalStateException("Android returned an unreadable screenshot."))
            }

            override fun onFailure(errorCode: Int) {
                val why = when (errorCode) {
                    ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "too soon after the previous one, wait a second"
                    ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "the app on screen forbids screenshots"
                    ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "the display is off"
                    else -> "Android error $errorCode"
                }
                result.completeExceptionally(IllegalStateException("Screenshot failed: $why."))
            }
        })
        val full = try {
            result.get(5, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            error(e.cause?.message ?: "Screenshot failed.")
        } catch (e: TimeoutException) {
            error("Screenshot failed: Android did not answer.")
        }
        val scale = minOf(1f, maxSize.toFloat() / maxOf(full.width, full.height))
        val image = if (scale < 1f) Bitmap.createScaledBitmap(full, (full.width * scale).toInt(), (full.height * scale).toInt(), true) else full
        val bytes = ByteArrayOutputStream()
        if (format == "png") image.compress(Bitmap.CompressFormat.PNG, 100, bytes) else image.compress(Bitmap.CompressFormat.JPEG, 75, bytes)
        return JSONObject()
            .put("image_base64", Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)) // sent as MCP image content by Rust
            .put("mime_type", if (format == "png") "image/png" else "image/jpeg")
            .put("image_width", image.width).put("image_height", image.height)
            .put("screen_width", full.width).put("screen_height", full.height)
            .put("image_to_screen_factor", full.width.toDouble() / image.width)
            .put("note", "Multiply image coordinates by image_to_screen_factor to get the screen pixels screen_tap and screen_swipe expect.")
    }

    // ---- Acting ----

    private fun tap(a: JSONObject): JSONObject {
        val long = a.optBoolean("long_press")
        val duration = if (long) 700L else 60L
        val node = node(a)
        if (node == null) {
            gesture(Path().apply { moveTo(a.getInt("x").toFloat(), a.getInt("y").toFloat()) }, duration)
            return JSONObject().put("tapped", "point")
        }
        // The node with the text is often a child of the clickable one.
        var target: AccessibilityNodeInfo? = node
        while (target != null && !(if (long) target.isLongClickable else target.isClickable)) target = target.parent
        if (target?.performAction(if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK) == true) {
            return JSONObject().put("tapped", "node")
        }
        // Views that handle touches themselves (web content, games) ignore the click action: touch their centre.
        val bounds = Rect().also(node::getBoundsInScreen)
        gesture(Path().apply { moveTo(bounds.exactCenterX(), bounds.exactCenterY()) }, duration)
        return JSONObject().put("tapped", "point").put("x", bounds.centerX()).put("y", bounds.centerY())
    }

    // ---- What an action is about to touch (for the approval rules in Rust) ----

    /** The node under a point: in the topmost window there, the deepest visible node. Null when it cannot be known. */
    private fun under(x: Int, y: Int): AccessibilityNodeInfo? {
        val bounds = Rect()
        fun deepest(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            n.getBoundsInScreen(bounds)
            if (!n.isVisibleToUser || !bounds.contains(x, y)) return null
            // Later children are drawn on top.
            for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let { deepest(it) }?.let { return it }
            return n
        }
        // The keyboard, a system dialog or a heads-up notification can cover the app: a tap lands on the top window.
        val top = windows.sortedByDescending { it.layer }.firstOrNull { w -> Rect().also(w::getBoundsInScreen).contains(x, y) }
        val root = if (top != null) top.root else rootInActiveWindow
        return root?.let { deepest(it) }
    }

    /** The node the call acts on, or null (reading, or a point where nothing can be identified). */
    private fun target(tool: String, a: JSONObject): AccessibilityNodeInfo? = when (tool) {
        "screen_tap" -> node(a) ?: run {
            if (!a.has("x") || !a.has("y")) error("Give node, or both x and y.")
            under(a.getInt("x"), a.getInt("y"))
        }
        "screen_swipe" -> under(a.getInt("x1"), a.getInt("y1"))
        "screen_type" -> input(a)
        "screen_scroll" -> node(a)
        else -> null
    }

    /** What a node says it is: its own words and those of the button it belongs to. */
    private fun describe(node: AccessibilityNodeInfo): JSONObject {
        // The tapped node is often a label or an icon inside the clickable element.
        var button: AccessibilityNodeInfo? = node
        while (button != null && !button.isClickable) button = button.parent
        val texts = LinkedHashSet<String>()
        val descriptions = LinkedHashSet<String>()
        fun gather(n: AccessibilityNodeInfo) {
            if (texts.size + descriptions.size >= 12) return
            // Not what the user typed in a field: it says nothing about the action and may be private.
            if (!n.isEditable && !n.isPassword) n.text?.toString()?.takeIf { it.isNotBlank() }?.let(texts::add)
            n.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let(descriptions::add)
            for (i in 0 until n.childCount) n.getChild(i)?.let { gather(it) }
        }
        gather(button ?: node)
        val ids = listOfNotNull(node.viewIdResourceName, button?.viewIdResourceName).map { it.substringAfter(":id/") }.distinct()
        val bounds = Rect().also(node::getBoundsInScreen)
        return JSONObject()
            .put("text", texts.joinToString(" | ").take(300))
            .put("description", descriptions.joinToString(" | ").take(300))
            .put("view_id", ids.joinToString(" "))
            .put("hint", node.hintText?.toString().orEmpty())
            .put("password", node.isPassword)
            .put("identified", texts.isNotEmpty() || descriptions.isNotEmpty() || ids.isNotEmpty())
            // Identity of the target, for the "screen changed" check; not its text, which may tick (a timer, a price).
            .put("where", "${node.className}/${ids.joinToString(" ")}/${bounds.toShortString()}")
    }

    /** The field a screen_type call writes to: its node, or the one with the keyboard focus. */
    private fun input(a: JSONObject): AccessibilityNodeInfo? = node(a) ?: rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

    private fun type(a: JSONObject): JSONObject {
        val field = input(a) ?: error("No text field has the focus. Tap one first, or give its node.")
        if (!field.isEditable) error("This node is not a text field.")
        val text = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, a.getString("text")) }
        if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, text)) error("The app refused the text.")
        val out = JSONObject().put("typed", true)
        if (a.optBoolean("submit")) out.put("submitted", field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id))
        return out
    }

    private fun gesture(path: Path, durationMs: Long) {
        val done = CompletableFuture<Boolean>()
        val description = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs)).build()
        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                done.complete(true)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                done.complete(false)
            }
        }
        val completed = try {
            dispatchGesture(description, callback, null) && done.get(durationMs + 3000, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            false
        }
        if (!completed) error("Android cancelled the gesture (the user touched the screen, or it is locked).")
    }

    /** Persistent notification while an assistant uses the screen; it goes away after a quiet half minute. */
    private fun notice(tool: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(NOTICE_CHANNEL, "Screen control", NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(this, NOTICE_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("An AI assistant is using your screen")
            .setContentText("Last action: $tool. Turn off Screen control in Unchained Droid to stop it.")
            .setOngoing(true)
            .setSilent(true)
            .build()
        manager.notify(NOTICE_ID, notification)
        handler.removeCallbacks(hideNotice)
        handler.postDelayed(hideNotice, 30_000)
    }

    companion object {
        @Volatile private var instance: ScreenService? = null

        private const val MAX_NODES = 400
        private const val MAX_TEXT = 200
        private const val NOTICE_CHANNEL = "screen_control"
        private const val NOTICE_ID = 2
        private val GLOBAL = mapOf(
            "back" to GLOBAL_ACTION_BACK, "home" to GLOBAL_ACTION_HOME, "recents" to GLOBAL_ACTION_RECENTS,
            "notifications" to GLOBAL_ACTION_NOTIFICATIONS, "quick_settings" to GLOBAL_ACTION_QUICK_SETTINGS,
        )

        private fun service() = instance ?: error("The accessibility service is not connected. Ask the user to switch it off and on again in Settings > Accessibility.")

        fun call(tool: String, a: JSONObject): JSONObject = service().run(tool, a)

        /**
         * What Rust needs to decide whether [tool] may run with [args], and to describe it to the user:
         * the app the call touches, the target node, and a fingerprint that changes when the screen does.
         * A node id that is no longer valid fails here, before anything is asked or done.
         */
        fun context(tool: String, args: JSONObject): JSONObject {
            val service = service()
            val target = service.target(tool, args)
            val window = target ?: service.rootInActiveWindow
            val pkg = window?.packageName?.toString().orEmpty()
            val pm = service.packageManager
            val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
            val described = target?.let(service::describe)
            return JSONObject()
                .put("package", pkg)
                .put("app_label", label)
                .put("own_app", pkg == service.packageName)
                .put("target", described ?: JSONObject.NULL)
                .put("fingerprint", "$pkg/${window?.windowId}/${described?.optString("where")}")
        }
    }
}
