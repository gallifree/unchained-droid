// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

package fr.gallifree.unchaineddroid

import android.app.Application
import android.content.Context
import android.content.Intent
import android.util.Log
import fr.gallifree.unchaineddroid.bridge.NativeBridge
import fr.gallifree.unchaineddroid.bridge.Platform

/** Process entry point: loads the Rust library and hands it the object it calls back. */
class UnchainedDroidApp : Application() {
    override fun onCreate() {
        super.onCreate()
        System.loadLibrary("unchaineddroid")
        NativeBridge.nativeInit(Platform(this), filesDir.absolutePath)
        if (NativeBridge.command("state").optBoolean("enabled")) setServer(this, true)
    }

    companion object {
        /** The foreground service is the server: starting it starts listening, stopping it frees the port. */
        fun setServer(context: Context, on: Boolean) {
            val intent = Intent(context, McpService::class.java)
            try {
                if (on) context.startForegroundService(intent) else context.stopService(intent)
            } catch (e: Exception) {
                // Android refuses to start it when the process was woken in the background; opening the app starts it.
                Log.w(Platform.TAG, "MCP service not ${if (on) "started" else "stopped"}", e)
            }
        }
    }
}
