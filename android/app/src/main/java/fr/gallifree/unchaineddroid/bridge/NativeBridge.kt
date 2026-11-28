// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

package fr.gallifree.unchaineddroid.bridge

import org.json.JSONObject

/**
 * Kotlin → Rust calls. Implemented in `crates/phone_android/src/jni_bridge.rs`.
 * Keep signatures in sync with the Rust side (names are resolved by JNI mangling).
 */
object NativeBridge {
    /** Registers [platform] as the target of Rust → Kotlin calls and loads the settings from [filesDir]. */
    @JvmStatic external fun nativeInit(platform: Platform, filesDir: String)

    /** One JSON command (`{"cmd": "state" | "set" | "set_tool" | "new_token" | "rotate_tunnel" | "start" | "stop", ...}`); answers the full state. */
    @JvmStatic external fun nativeCommand(json: String): String

    fun command(cmd: String, args: JSONObject = JSONObject()): JSONObject = JSONObject(nativeCommand(args.put("cmd", cmd).toString()))
}
