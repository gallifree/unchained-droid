// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

//! Public URL for the MCP server: an exposr client registered on
//! [`TUNNEL_BASE`] (same approach as Rustart). The URL holds a secret path;
//! the MCP token is still required on top of it.

use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

use phone_mcp::Core;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use tokio::task::JoinHandle;

/// exposr server: registration API and public HTTPS base of the tunnel URLs.
const TUNNEL_BASE: &str = "https://t.gallifree.app";
/// Where exposr forwards self-registered tunnels unless it honours `port`.
const EXPOSR_DEFAULT_PORT: u16 = 8765;

/// Credentials from `POST /api/register`, saved in `<files dir>/tunnel.json`.
#[derive(Clone, Serialize, Deserialize)]
struct Tunnel {
    server: String,
    fingerprint: String,
    token: String,
    /// `/t/<secret>`: the secret part of the public URL.
    path: String,
    /// Local port the exposr server forwards this tunnel to.
    port: u16,
}

struct State {
    task: Option<JoinHandle<()>>,
    url: Option<String>,
    status: String,
}

static STATE: Mutex<State> = Mutex::new(State { task: None, url: None, status: String::new() });

fn runtime() -> &'static tokio::runtime::Runtime {
    static RT: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
    RT.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread().worker_threads(2).thread_name("mcp-tunnel").enable_all().build().expect("tokio runtime")
    })
}

/// `(public MCP URL without the token, status line)` for the settings screen.
pub fn status() -> (Option<String>, String) {
    let state = STATE.lock().unwrap();
    (state.url.clone(), state.status.clone())
}

fn report(url: Option<String>, text: &str) {
    let mut state = STATE.lock().unwrap();
    (state.url, state.status) = (url, text.to_owned());
}

/// Turn the tunnel on or off. Enabling while it already runs changes nothing,
/// unless `rotate` asks the server for a new URL.
pub fn set(core: &Arc<Core>, enabled: bool, rotate: bool) {
    {
        let mut state = STATE.lock().unwrap();
        if enabled && !rotate && state.task.is_some() {
            return;
        }
        if let Some(task) = state.task.take() {
            task.abort();
        }
    }
    if !enabled {
        return report(None, "");
    }
    report(None, if rotate { "Getting a new URL…" } else { "Connecting…" });

    let core = core.clone();
    let task = runtime().spawn(async move {
        let tunnel = loop {
            let core = core.clone();
            let result = tokio::task::spawn_blocking(move || register(&core, rotate)).await;
            match result.unwrap_or_else(|e| Err(Failure::Retry(e.to_string()))) {
                Ok(t) => break t,
                Err(Failure::Fatal(e)) => return report(None, &e),
                Err(Failure::Retry(e)) => {
                    log::warn!("MCP tunnel registration failed: {e}");
                    report(None, &format!("Tunnel unavailable ({e}). Retrying in 30 s…"));
                }
            }
            tokio::time::sleep(Duration::from_secs(30)).await;
        };
        let tls = match exposr_proto::tls::client_config(exposr_proto::tls::Trust::Fingerprint(tunnel.fingerprint)) {
            Ok(tls) => tls,
            Err(e) => return report(None, &format!("Tunnel error: {e}")),
        };
        // shortcut: "running" means registered; reachability isn't probed. Errors are in logcat (tag exposr).
        report(Some(format!("{TUNNEL_BASE}{}/mcp", tunnel.path)), "Tunnel running.");
        exposr_client::run(exposr_client::Config { server: tunnel.server, server_name: None, token: tunnel.token, tls }).await;
    });
    STATE.lock().unwrap().task = Some(task);
}

enum Failure {
    /// Network trouble: try again later.
    Retry(String),
    /// Needs the user: retrying would only create more registrations.
    Fatal(String),
}

/// Saved credentials, or new ones from the server (registering, or rotating the URL secret).
fn register(core: &Core, rotate: bool) -> Result<Tunnel, Failure> {
    let port = core.config().port;
    let file = core.dir().join("tunnel.json");
    let saved: Option<Tunnel> = std::fs::read_to_string(&file).ok().and_then(|s| serde_json::from_str(&s).ok());
    if let Some(t) = &saved
        && !rotate
        && t.port == port
    {
        return Ok(t.clone());
    }
    let post = |mut body: Value| -> Result<Value, String> {
        body["port"] = port.into();
        let request = json!({ "url": format!("{TUNNEL_BASE}/api/register"), "body": body.to_string() });
        let reply = core.platform().call("_http_post", &request)?;
        serde_json::from_str(reply.as_str().unwrap_or_default()).map_err(|e| format!("bad reply: {e}"))
    };
    let reply = match &saved {
        // The client may have been deleted on the server: register again.
        Some(t) => post(json!({ "token": t.token })).or_else(|e| if e.starts_with("HTTP 401") { post(json!({})) } else { Err(e) }),
        None => post(json!({})),
    }
    .map_err(Failure::Retry)?;
    let field = |k: &str| reply[k].as_str().map(str::to_owned).ok_or_else(|| Failure::Retry(format!("reply without {k}")));
    let t = Tunnel {
        server: field("server")?,
        fingerprint: field("fingerprint")?,
        token: field("token").or_else(|e| saved.map(|t| t.token).ok_or(e))?,
        path: field("path")?,
        port: reply["local_port"].as_u64().map_or(EXPOSR_DEFAULT_PORT, |p| p as u16),
    };
    std::fs::write(&file, serde_json::to_string(&t).unwrap()).map_err(|e| Failure::Retry(format!("cannot save {}: {e}", file.display())))?;
    if t.port != port {
        // Never run this tunnel: it would expose whatever listens on that other port (Rustart's server).
        return Err(Failure::Fatal(format!(
            "This Exposr server forwards phone tunnels to port {}, not {port}. Set the port to {} here \
             (and turn off Rustart's MCP server), or update Exposr.",
            t.port, t.port
        )));
    }
    Ok(t)
}
