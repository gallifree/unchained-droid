// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

package fr.gallifree.unchaineddroid.caps

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import fr.gallifree.unchaineddroid.bridge.open
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Clipboard text. Writing works from the background; reading needs focus (see [ClipboardActivity]). */
class Clipboard(private val app: Context) {
    // Created here, on the main thread, like every system service of this layer.
    private val manager = app.getSystemService(ClipboardManager::class.java)

    fun call(tool: String, a: JSONObject): Any = when (tool) {
        "clipboard_write" -> {
            val text = a.getString("text")
            manager.setPrimaryClip(ClipData.newPlainText("Unchained Droid", text))
            JSONObject().put("written_characters", text.length)
        }
        "clipboard_read" -> {
            val result = CompletableFuture<String?>()
            ClipboardActivity.pending = result
            app.open(Intent(app, ClipboardActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION))
            val text = try {
                result.get(4, TimeUnit.SECONDS)
            } catch (e: TimeoutException) {
                error("Could not read the clipboard: the phone must be unlocked with its screen on.")
            } finally {
                ClipboardActivity.pending = null
            }
            JSONObject().put("text", text ?: JSONObject.NULL).put("empty", text == null)
        }
        else -> error("unknown tool $tool")
    }
}

/**
 * Since Android 10 only the focused app (or the keyboard) may read the clipboard. This transparent
 * screen takes focus, reads the text, hands it to the waiting tool call and closes at once.
 */
class ClipboardActivity : Activity() {
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        pending?.complete(clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString())
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }

    companion object {
        @Volatile var pending: CompletableFuture<String?>? = null
    }
}
