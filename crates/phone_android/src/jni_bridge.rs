// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

//! JNI bridge — the **only** module that uses the `jni` crate.
//!
//! Kotlin counterpart: `fr.gallifree.unchaineddroid.bridge.NativeBridge` (Kotlin →
//! Rust) and `fr.gallifree.unchaineddroid.bridge.Platform` (Rust → Kotlin). Keep the
//! signatures in sync. Everything crosses the bridge as JSON strings, so new
//! tools need no new JNI code.

use std::sync::{Arc, Mutex};

use jni::errors::{LogErrorAndDefault, Result};
use jni::objects::{JClass, JObject, JString, JValue};
use jni::refs::Global;
use jni::{Env, EnvUnowned, JavaVM, jni_sig, jni_str};
use serde_json::Value;

/// Global ref to the Kotlin `Platform` object. We call methods on a stored
/// object instead of looking classes up by name: `FindClass` from a native
/// thread only sees system classes on Android.
static PLATFORM: Mutex<Option<Arc<Global<JObject<'static>>>>> = Mutex::new(None);

/// `nativeInit(platform: Platform, filesDir: String)` — called once from `Application.onCreate`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_fr_gallifree_unchaineddroid_bridge_NativeBridge_nativeInit<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    platform: JObject<'local>,
    files_dir: JString<'local>,
) {
    env.with_env(|env| -> Result<()> {
        #[cfg(target_os = "android")]
        android_logger::init_once(android_logger::Config::default().with_max_level(log::LevelFilter::Info).with_tag("UnchainedDroid"));
        *PLATFORM.lock().unwrap() = Some(Arc::new(env.new_global_ref(&platform)?));
        crate::init(files_dir.try_to_string(env)?.into(), Android);
        Ok(())
    })
    .resolve::<LogErrorAndDefault>()
}

/// `nativeCommand(json: String): String` — see [`crate::command`].
#[unsafe(no_mangle)]
pub extern "system" fn Java_fr_gallifree_unchaineddroid_bridge_NativeBridge_nativeCommand<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    request: JString<'local>,
) -> JString<'local> {
    env.with_env(|env| -> Result<JString<'local>> {
        let request = request.try_to_string(env)?;
        env.new_string(crate::command(&request).to_string())
    })
    .resolve::<LogErrorAndDefault>()
}

/// Runs tools through `Platform.call(name: String, args: String): String`,
/// which answers `{"ok": <result>}` or `{"error": "<message>"}`.
struct Android;

impl phone_mcp::Platform for Android {
    fn call(&self, name: &str, args: &Value) -> std::result::Result<Value, String> {
        let platform = PLATFORM.lock().unwrap().clone().ok_or("the Android side is not registered yet")?;
        let reply = JavaVM::singleton()
            .and_then(|vm| vm.attach_current_thread(|env: &mut Env<'_>| -> Result<String> {
                let (name, args) = (env.new_string(name)?, env.new_string(args.to_string())?);
                let value = env
                    .call_method(
                        &*platform,
                        jni_str!("call"),
                        jni_sig!("(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;"),
                        &[JValue::Object(&name), JValue::Object(&args)],
                    )?
                    .l()?;
                env.cast_local::<JString>(value)?.try_to_string(env)
            }))
            .map_err(|e| format!("the call into Android failed: {e}"))?;
        let mut reply: Value = serde_json::from_str(&reply).map_err(|e| format!("bad reply from Android: {e}"))?;
        match reply.get("error") {
            Some(e) => Err(e.as_str().unwrap_or("unknown Android error").to_owned()),
            None => Ok(reply["ok"].take()),
        }
    }
}
