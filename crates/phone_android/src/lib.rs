// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

//! # phone_android
//!
//! Android host for `phone_mcp`:
//! - [`jni_bridge`]: **the only module that touches JNI** (two native methods
//!   for Kotlin, one Kotlin method for Rust);
//! - [`tunnel`]: public URL through an exposr client;
//! - this file: the server's lifecycle and the settings screen's commands.
//!
//! Compiles on the host too, so `cargo check` catches errors without the NDK.

pub mod jni_bridge;
mod tunnel;

use std::path::PathBuf;
use std::sync::{Arc, Mutex, OnceLock};

use phone_mcp::{Core, Listener, Platform};
use serde_json::{Value, json};

static CORE: OnceLock<Arc<Core>> = OnceLock::new();
static LISTENER: Mutex<Option<Listener>> = Mutex::new(None);
/// Why the server could not start (port in use...): the system's message, shown in the app after "Cannot start on port".
static SERVER_ERROR: Mutex<String> = Mutex::new(String::new());

/// Called once per process, from `Application.onCreate`.
pub fn init(dir: PathBuf, platform: impl Platform) {
    CORE.get_or_init(|| Core::load(dir, platform));
}

/// One request from the Kotlin side (settings screen or foreground service):
/// `{"cmd": "...", ...}`. Always answers with the full state, so the screen
/// redraws from a single source of truth.
pub fn command(request: &str) -> Value {
    let Some(core) = CORE.get() else { return json!({ "error": "not initialised" }) };
    let request: Value = serde_json::from_str(request).unwrap_or(Value::Null);
    let mut listener = LISTENER.lock().unwrap();
    match request["cmd"].as_str().unwrap_or_default() {
        // From the foreground service: it owns the server's lifetime.
        "start" => start(core, &mut listener),
        "stop" => stop(&mut listener),
        "set" => {
            let port = request["port"].as_u64().filter(|p| (1024..=65535).contains(p)).map(|p| p as u16);
            let restart = listener.is_some() && port.is_some_and(|p| p != core.config().port);
            core.update(|c| {
                c.enabled = request["enabled"].as_bool().unwrap_or(c.enabled);
                c.tunnel = request["tunnel"].as_bool().unwrap_or(c.tunnel);
                c.screen_control = request["screen_control"].as_bool().unwrap_or(c.screen_control);
                if let Some(apps) = request["sensitive_apps"].as_array() {
                    c.sensitive_apps = apps.iter().filter_map(|a| Some(a.as_str()?.trim().to_owned())).filter(|a| !a.is_empty()).collect();
                }
                c.port = port.unwrap_or(c.port);
            });
            if restart {
                stop(&mut listener);
                start(core, &mut listener);
            } else if listener.is_some() {
                tunnel::set(core, core.config().tunnel, false);
            }
        }
        "set_tool" => {
            if let (Some(name), Some(enabled)) = (request["name"].as_str(), request["enabled"].as_bool()) {
                core.update(|c| {
                    c.tools.insert(name.to_owned(), enabled);
                });
            }
        }
        // A tap on Approve or Deny in the phone's approval notification.
        "approval" => {
            if let (Some(id), Some(approved)) = (request["id"].as_str(), request["approved"].as_bool()) {
                core.decide(id, approved);
            }
        }
        "set_level" => {
            let tool = request["name"].as_str().and_then(phone_mcp::tools::find);
            let level = serde_json::from_value::<phone_mcp::guard::Level>(request["level"].clone()).ok();
            if let (Some(tool), Some(level)) = (tool, level) {
                core.update(|c| {
                    c.levels.insert(tool.name.to_owned(), level);
                });
            }
        }
        "new_token" => core.update(|c| c.token = phone_mcp::random_token()),
        "rotate_tunnel" if listener.is_some() => tunnel::set(core, core.config().tunnel, true),
        _ => {}
    }
    let (tunnel_url, (tunnel_status, tunnel_detail)) = tunnel::status();
    let mut state = core.state();
    state["running"] = listener.is_some().into();
    state["server_error"] = SERVER_ERROR.lock().unwrap().clone().into();
    // "" rather than null: org.json reads a JSON null string as the text "null".
    state["tunnel_url"] = tunnel_url.unwrap_or_default().into();
    state["tunnel_status"] = tunnel_status.into();
    state["tunnel_detail"] = tunnel_detail.into();
    state
}

fn start(core: &Arc<Core>, listener: &mut Option<Listener>) {
    if listener.is_none() {
        let result = phone_mcp::listen(core.clone(), core.config().port);
        *SERVER_ERROR.lock().unwrap() = result.as_ref().err().map(|e| e.to_string()).unwrap_or_default();
        *listener = result.ok();
    }
    tunnel::set(core, listener.is_some() && core.config().tunnel, false);
}

fn stop(listener: &mut Option<Listener>) {
    if let Some(core) = CORE.get() {
        tunnel::set(core, false, false);
    }
    if let Some(listener) = listener.take() {
        listener.stop();
    }
}
