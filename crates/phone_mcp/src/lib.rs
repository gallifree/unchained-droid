// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

//! # phone_mcp
//!
//! An [MCP](https://modelcontextprotocol.io) server that exposes phone
//! capabilities to AI assistants as typed tools.
//!
//! - Transport: Streamable HTTP, `POST /mcp`, JSON responses only (no SSE, no
//!   sessions). Bound to **127.0.0.1**; remote access goes through a tunnel.
//! - Every request must carry the token: `Authorization: Bearer <token>`, or
//!   `POST /mcp/<token>` for clients that cannot send headers.
//! - [`Core`] owns the settings, the per-tool switches, the confirmation step
//!   and the audit log. The host provides a [`Platform`] that runs the tools.
//! - Platform-independent, so everything here is tested on the PC.

// The tool list in `tools` holds large `json!` literals.
#![recursion_limit = "256"]

pub mod guard;
mod protocol;
pub mod tools;

use std::collections::{BTreeMap, HashMap, VecDeque};
use std::io::{Read, Write};
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use tiny_http::{Header, Method, Response, Server};

pub use protocol::{Outcome, handle_body};
use guard::Level;
use tools::Tool;

/// Not 8765: Rustart's MCP server uses it on the same phone.
pub const DEFAULT_PORT: u16 = 8770;

/// Bodies above this size are refused (the largest argument is a clipboard text).
const MAX_BODY: usize = 1 << 20;
/// Audit entries kept in memory and shown in the app.
const AUDIT_SHOWN: usize = 300;
/// How long the user has to answer an approval request, and the assistant to use the answer.
const APPROVAL_TTL: Duration = Duration::from_secs(60);

/// What the host provides: runs one tool on the device. Called from the server thread.
pub trait Platform: Send + Sync + 'static {
    /// `name` is a tool name, or an internal call starting with `_`
    /// (`_permissions` returns `{ "<permission key>": bool }`).
    fn call(&self, name: &str, args: &Value) -> Result<Value, String>;
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct Config {
    /// The user wants the server running.
    pub enabled: bool,
    pub port: u16,
    pub token: String,
    /// Public URL through exposr.
    pub tunnel: bool,
    /// Per-tool switches set by the user; other tools follow [`Tool::sensitive`].
    pub tools: BTreeMap<String, bool>,
    /// Master switch of the `screen_*` tools (reading and controlling the screen).
    pub screen_control: bool,
    /// Screen tools ask for approval when the package name of the app in
    /// front contains one of these (case-insensitive).
    pub sensitive_apps: Vec<String>,
    /// Approval levels chosen by the user; other tools follow [`Tool::ask`].
    pub levels: BTreeMap<String, Level>,
}

impl Default for Config {
    fn default() -> Self {
        Config {
            enabled: false,
            port: DEFAULT_PORT,
            token: random_token(),
            tunnel: false,
            tools: BTreeMap::new(),
            screen_control: false,
            sensitive_apps: guard::SENSITIVE_APPS.iter().map(|s| s.to_string()).collect(),
            levels: BTreeMap::new(),
        }
    }
}

/// 192 random bits in hex, from the kernel (no `rand` dependency).
pub fn random_token() -> String {
    let mut bytes = [0u8; 24];
    std::fs::File::open("/dev/urandom").and_then(|mut f| f.read_exact(&mut bytes)).expect("cannot read /dev/urandom");
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

pub struct Core {
    platform: Box<dyn Platform>,
    dir: PathBuf,
    config: Mutex<Config>,
    audit: Mutex<VecDeque<Value>>,
    /// Approval requests shown on the phone, by one-time id.
    approvals: Mutex<HashMap<String, Approval>>,
}

/// One request for the user's approval. Only a tap on the phone changes its
/// state; nothing a client sends can.
struct Approval {
    /// Tool, exact arguments and what was on screen: the approval is good for this and nothing else.
    key: String,
    tool: &'static str,
    app: String,
    target: String,
    state: Decision,
    asked: Instant,
}

#[derive(Clone, Copy, PartialEq)]
enum Decision {
    Pending,
    Approved,
    Denied,
}

/// What one tool call did, for the audit log.
#[derive(Default)]
struct Trace {
    app: String,
    target: String,
}

impl Core {
    /// Load `config.json` and `audit.jsonl` from `dir` (created on first use).
    pub fn load(dir: PathBuf, platform: impl Platform) -> Arc<Core> {
        let saved = std::fs::read_to_string(dir.join("config.json")).ok();
        let config: Option<Config> = saved.as_deref().and_then(|s| serde_json::from_str(s).ok());
        let log = std::fs::read_to_string(dir.join("audit.jsonl")).unwrap_or_default();
        let lines: Vec<&str> = log.lines().collect();
        let kept = &lines[lines.len().saturating_sub(AUDIT_SHOWN)..];
        if lines.len() > AUDIT_SHOWN * 4 {
            // Keep the file small: drop what the app no longer shows.
            let _ = std::fs::write(dir.join("audit.jsonl"), kept.join("\n") + "\n");
        }
        let core = Core {
            platform: Box::new(platform),
            audit: Mutex::new(kept.iter().filter_map(|l| serde_json::from_str(l).ok()).collect()),
            config: Mutex::new(config.clone().unwrap_or_default()),
            approvals: Mutex::default(),
            dir,
        };
        if config.is_none() {
            core.update(|_| {}); // save the new token
        }
        Arc::new(core)
    }

    pub fn platform(&self) -> &dyn Platform {
        &*self.platform
    }

    /// Where the settings are stored (the app's private files directory).
    pub fn dir(&self) -> &std::path::Path {
        &self.dir
    }

    pub fn config(&self) -> Config {
        self.config.lock().unwrap().clone()
    }

    /// Change the settings and save them.
    pub fn update(&self, change: impl FnOnce(&mut Config)) {
        let mut config = self.config.lock().unwrap();
        change(&mut config);
        if let Err(e) = std::fs::write(self.dir.join("config.json"), serde_json::to_string_pretty(&*config).unwrap()) {
            log::error!("cannot save settings: {e}");
        }
    }

    pub fn tool_enabled(&self, tool: &Tool) -> bool {
        let config = self.config.lock().unwrap();
        (config.screen_control || !tool.screen) && config.tools.get(tool.name).copied().unwrap_or(!tool.sensitive)
    }

    /// Settings, tools and audit log (newest first) for the settings screen.
    pub fn state(&self) -> Value {
        let config = self.config();
        let tools: Vec<Value> = tools::TOOLS
            .iter()
            .map(|t| {
                json!({
                    "name": t.name, "title": t.title, "group": t.group, "permission": t.permission,
                    "sensitive": t.sensitive, "ask": self.level(t), "screen_content": t.screen_content,
                    // The screen shows the tool's own switch; the master switch is separate.
                    "enabled": config.tools.get(t.name).copied().unwrap_or(!t.sensitive),
                })
            })
            .collect();
        let audit: Vec<Value> = self.audit.lock().unwrap().iter().rev().cloned().collect();
        json!({
            "enabled": config.enabled, "port": config.port, "token": config.token, "tunnel": config.tunnel,
            "screen_control": config.screen_control, "sensitive_apps": config.sensitive_apps,
            "tools": tools, "audit": audit,
        })
    }

    fn authorized(&self, presented: &str) -> bool {
        let config = self.config.lock().unwrap();
        let (a, b) = (presented.as_bytes(), config.token.as_bytes());
        // Constant time, so response timing does not reveal the token.
        a.len() == b.len() && a.iter().zip(b).fold(0, |diff, (x, y)| diff | (x ^ y)) == 0
    }

    /// When `tool` asks for approval: the user's choice, or the tool's default.
    pub fn level(&self, tool: &Tool) -> Level {
        self.config.lock().unwrap().levels.get(tool.name).copied().unwrap_or(tool.ask)
    }

    fn log(&self, tool: &str, arguments: &str, trace: &Trace, outcome: &str, error: Option<&String>) {
        let entry = json!({
            "time": SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_millis() as u64),
            "tool": tool,
            "arguments": arguments,
            "app": trace.app,
            "target": trace.target,
            "outcome": outcome,
            "error": error,
        });
        let file = std::fs::OpenOptions::new().create(true).append(true).open(self.dir.join("audit.jsonl"));
        if let Err(e) = file.and_then(|mut f| writeln!(f, "{entry}")) {
            log::error!("cannot write the audit log: {e}");
        }
        let mut audit = self.audit.lock().unwrap();
        audit.push_back(entry);
        if audit.len() > AUDIT_SHOWN {
            audit.pop_front();
        }
    }

    /// Run a tool for a client, with every check, and record it in the audit
    /// log. `None` = no such tool. `Err` is shown to the model as a tool error.
    pub fn call_tool(&self, name: &str, args: Value) -> Option<Result<Value, String>> {
        let tool = tools::find(name)?;
        let mut shown: String = args.to_string().chars().take(300).collect();
        if matches!(tool.name, "clipboard_write" | "screen_type") {
            shown = "(text not logged)".into(); // may be a password
        }
        let mut trace = Trace::default();
        let (outcome, result) = self.run(tool, args, &mut trace);
        self.log(name, &shown, &trace, outcome, result.as_ref().err());
        Some(result)
    }

    /// The user tapped Approve or Deny on the phone. This is the only way an
    /// approval is granted; it is not reachable from the MCP endpoint.
    pub fn decide(&self, id: &str, approved: bool) {
        let mut approvals = self.approvals.lock().unwrap();
        let Some(approval) = approvals.get_mut(id).filter(|a| a.state == Decision::Pending && a.asked.elapsed() < APPROVAL_TTL) else {
            return;
        };
        approval.state = if approved { Decision::Approved } else { Decision::Denied };
        // The assistant gets as long to use the answer as the user had to give it.
        approval.asked = Instant::now();
        let trace = Trace { app: approval.app.clone(), target: approval.target.clone() };
        let tool = approval.tool;
        drop(approvals);
        self.log(tool, "", &trace, if approved { "approved by the user" } else { "denied by the user" }, None);
    }

    /// Forget approvals past their time, and take their prompts off the phone.
    fn expire_approvals(&self) {
        let mut expired = Vec::new();
        self.approvals.lock().unwrap().retain(|id, a| {
            let keep = a.asked.elapsed() < APPROVAL_TTL;
            if !keep {
                expired.push((id.clone(), a.tool, a.state, Trace { app: a.app.clone(), target: a.target.clone() }));
            }
            keep
        });
        for (id, tool, state, trace) in expired {
            let _ = self.platform.call("_approval_hide", &json!({ "id": id }));
            let outcome = match state {
                Decision::Pending => "approval expired: no answer",
                Decision::Approved => "approval expired: not used",
                Decision::Denied => continue,
            };
            self.log(tool, "", &trace, outcome, None);
        }
    }

    fn run(&self, tool: &Tool, mut args: Value, trace: &mut Trace) -> (&'static str, Result<Value, String>) {
        if !self.tool_enabled(tool) {
            let msg = format!("The tool {} is turned off in the Unchained Droid app. Only the user can turn it on, in the app's settings.", tool.name);
            return ("refused: tool disabled", Err(msg));
        }
        if args.get("confirm").is_some() {
            let msg = "\"confirm\" is not accepted: only the user can approve, on the phone. Call without it; if the answer is \
                       confirmation_required, wait for the user to tap Approve, then call again with the approval_id.";
            return ("refused: self-approval", Err(msg.into()));
        }
        let presented = args.as_object_mut().and_then(|a| a.remove("approval_id")).and_then(|id| id.as_str().map(str::to_owned));
        if let Err(e) = tools::validate(&tool.schema, &args, "arguments") {
            return ("refused: invalid arguments", Err(e));
        }
        if let Some(permission) = tool.permission {
            let granted = self.platform.call("_permissions", &json!({})).is_ok_and(|p| p[permission] == true);
            if !granted {
                let msg = format!(
                    "The Android permission \"{permission}\" is not granted. Ask the user to open the Unchained Droid app and tap Grant next to it, then retry."
                );
                return ("refused: permission missing", Err(msg));
            }
        }
        self.expire_approvals();
        // While a prompt is on the phone, the assistant may not touch the screen: it could tap Approve itself.
        let waiting = |id: &String, a: &Approval| a.state == Decision::Pending && Some(id) != presented.as_ref();
        if tool.screen && !tool.read_only && self.approvals.lock().unwrap().iter().any(|(id, a)| waiting(id, a)) {
            let msg = "An approval request is waiting for the user on the phone. Screen actions are paused until they answer or it expires (60 s).";
            return ("refused: approval pending", Err(msg.into()));
        }

        // What is on screen, for the tools that read it or act on it.
        let mut context = Value::Null;
        if tool.screen_content {
            context = match self.platform.call("_screen_context", &json!({ "tool": tool.name, "args": args })) {
                Ok(context) => context,
                Err(e) => return ("failed", Err(e)),
            };
            trace.app = context["package"].as_str().unwrap_or_default().to_owned();
            trace.target = ["text", "description", "view_id"].iter().filter_map(|k| context["target"][k].as_str()).find(|t| !t.is_empty()).unwrap_or_default().to_owned();
            if context["own_app"] == true {
                // Its screen shows the token and the switches that restrain the assistant.
                let msg = "The Unchained Droid app is in front and is off limits. Use screen_global_action (home or back) to leave it.";
                return ("refused: own app", Err(msg.into()));
            }
            if tool.name == "screen_screenshot" && guard::is_otp_app(&trace.app) {
                // One-time codes cannot be masked in an image.
                return ("refused: authenticator app", Err("Screenshots of authenticator and password apps are not allowed. Use screen_read: codes are masked.".into()));
            }
        }

        let reason = match self.level(tool) {
            Level::Never => None,
            Level::Always => guard::Reason::new("always", ""),
            Level::Auto => guard::classify(tool.name, &args, &context, &self.config.lock().unwrap().sensitive_apps),
        };
        if let Some(reason) = reason {
            // serde_json keeps object keys sorted, so equal arguments give equal keys.
            let key = format!("{} {args} {}", tool.name, context["fingerprint"]);
            let mut approvals = self.approvals.lock().unwrap();
            let state = presented.as_ref().and_then(|id| approvals.get(id)).map(|a| (a.state, a.key == key));
            match (state, presented) {
                // Used once: a second call needs a new approval.
                (Some((Decision::Approved, true)), Some(id)) => drop(approvals.remove(&id)),
                (Some((Decision::Denied, true)), Some(id)) => {
                    approvals.remove(&id);
                    return ("refused: denied by the user", Err("The user denied this action on the phone. Do not try it again unless they ask.".into()));
                }
                (Some((Decision::Pending, true)), Some(id)) => {
                    let request = json!({
                        "confirmation_required": true,
                        "approval_id": id,
                        "status": "waiting",
                        "message": "The user has not answered on the phone yet. Wait a few seconds, then call again with the same arguments and approval_id.",
                    });
                    return ("approval pending", Ok(request));
                }
                (state, presented) => {
                    if presented.is_some() && state.is_none() {
                        let msg = "This approval_id is unknown, already used, or expired (60 s). Call again without approval_id to ask the user again.";
                        return ("refused: approval invalid", Err(msg.into()));
                    }
                    // An approval for other arguments or another screen is worth nothing: cancel it and ask again.
                    if let Some(id) = presented {
                        approvals.remove(&id);
                        let _ = self.platform.call("_approval_hide", &json!({ "id": id }));
                    }
                    // Asking twice for the same thing shows one prompt.
                    let existing = approvals.iter().find(|(_, a)| a.key == key && a.state == Decision::Pending).map(|(id, _)| id.clone());
                    let id = match existing {
                        Some(id) => id,
                        None => {
                            let id = random_token()[..16].to_owned();
                            // The phone words the prompt in the user's language from these parts.
                            let typed = args.get("text").and_then(Value::as_str).filter(|_| tool.name == "screen_type");
                            let prompt = json!({
                                "id": id,
                                "tool": tool.name,
                                "tool_title": tool.title,
                                "reason_code": reason.code,
                                "reason_detail": reason.detail,
                                "app_label": context["app_label"],
                                "package": trace.app,
                                "target": trace.target,
                                "text": typed.map(|t| t.chars().take(200).collect::<String>()),
                                "submit": args["submit"] == true,
                                "arguments": args.to_string().chars().take(300).collect::<String>(),
                            });
                            if let Err(e) = self.platform.call("_approval_show", &prompt) {
                                return ("failed", Err(format!("The user could not be asked for approval, so nothing was done: {e}")));
                            }
                            let approval = Approval { key, tool: tool.name, app: trace.app.clone(), target: trace.target.clone(), state: Decision::Pending, asked: Instant::now() };
                            approvals.insert(id.clone(), approval);
                            id
                        }
                    };
                    let request = json!({
                        "confirmation_required": true,
                        "approval_id": id,
                        "reason": reason.to_string(),
                        "message": "Nothing was done. The user is being asked on the phone to approve exactly this call. Tell them to look at \
                                    their phone. Once they tap Approve, call again within 60 s with the same arguments plus this approval_id. \
                                    You cannot approve it yourself.",
                    });
                    return ("approval requested", Ok(request));
                }
            }
        }
        match self.platform.call(tool.name, &args) {
            Ok(mut value) => {
                if matches!(tool.name, "screen_read" | "notifications_list") {
                    guard::redact(&mut value, guard::is_otp_app(&trace.app));
                }
                ("done", Ok(value))
            }
            Err(e) => ("failed", Err(e)),
        }
    }
}

/// The running HTTP server. Dropping it without [`Listener::stop`] leaves it running.
pub struct Listener {
    pub addr: SocketAddr,
    stop: Arc<AtomicBool>,
    thread: JoinHandle<()>,
}

impl Listener {
    /// Stop serving and free the port (waits for the request in progress).
    pub fn stop(self) {
        self.stop.store(true, Ordering::Relaxed);
        let _ = self.thread.join();
    }
}

/// Bind `127.0.0.1:port` (0 = any free port) and serve on a background thread.
pub fn listen(core: Arc<Core>, port: u16) -> std::io::Result<Listener> {
    let server = Server::http(("127.0.0.1", port)).map_err(std::io::Error::other)?;
    let addr = server.server_addr().to_ip().ok_or_else(|| std::io::Error::other("not bound to an IP address"))?;
    let stop = Arc::new(AtomicBool::new(false));
    let stopped = stop.clone();
    // shortcut: one request at a time, so a slow tool delays the others; add a worker pool if several clients call at once.
    let thread = std::thread::Builder::new().name("mcp-server".into()).spawn(move || {
        log::info!("MCP server listening on http://{addr}/mcp");
        while !stopped.load(Ordering::Relaxed) {
            match server.recv_timeout(Duration::from_millis(300)) {
                Ok(Some(request)) => {
                    // A panic must never take the server (or the app) down.
                    if std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| serve(request, &core))).is_err() {
                        log::error!("MCP request handler panicked");
                    }
                }
                Ok(None) => {}
                Err(e) => {
                    log::error!("MCP listener failed: {e}");
                    break;
                }
            }
        }
        log::info!("MCP server stopped");
    })?;
    Ok(Listener { addr, stop, thread })
}

fn serve(mut request: tiny_http::Request, core: &Core) {
    let header = |name: &str| {
        request.headers().iter().find(|h| h.field.as_str().as_str().eq_ignore_ascii_case(name)).map(|h| h.value.as_str().to_owned())
    };
    let path = request.url().split('?').next().unwrap_or_default().to_owned();
    let bearer = header("Authorization").and_then(|v| {
        let (scheme, token) = v.split_once(' ')?;
        scheme.eq_ignore_ascii_case("Bearer").then(|| token.trim().to_owned())
    });
    // `/mcp/<token>`: for clients that can only be given a URL (claude.ai custom connectors).
    let token = bearer.or_else(|| path.strip_prefix("/mcp/").map(str::to_owned));

    let response = if path != "/mcp" && !path.starts_with("/mcp/") {
        text(404, "not found: the MCP endpoint is /mcp")
    } else if header("Origin").is_some() {
        // Browsers always send Origin on cross-site requests: refuse them all
        // (DNS-rebinding / drive-by protection required by the MCP spec).
        text(403, "requests from web pages are not allowed")
    } else if !token.is_some_and(|t| core.authorized(&t)) {
        text(401, "missing or wrong token").with_header(Header::from_bytes("WWW-Authenticate", "Bearer").unwrap())
    } else if *request.method() != Method::Post {
        // No server-initiated stream: GET (SSE) and DELETE (sessions) are unsupported.
        text(405, "only POST is supported").with_header(Header::from_bytes("Allow", "POST").unwrap())
    } else if !header("Content-Type").is_some_and(|c| c.to_ascii_lowercase().starts_with("application/json")) {
        text(415, "Content-Type must be application/json")
    } else {
        let mut body = Vec::new();
        match request.as_reader().take(MAX_BODY as u64 + 1).read_to_end(&mut body) {
            Err(e) => text(400, &format!("cannot read body: {e}")),
            Ok(_) if body.len() > MAX_BODY => text(413, "body too large"),
            Ok(_) => match handle_body(&body, core) {
                Outcome::Respond(value) => Response::from_string(value.to_string())
                    .with_status_code(200)
                    .with_header(Header::from_bytes("Content-Type", "application/json").unwrap()),
                Outcome::Accepted => text(202, ""),
            },
        }
    };
    if let Err(e) = request.respond(response) {
        log::warn!("MCP: cannot send response: {e}");
    }
}

fn text(status: u16, msg: &str) -> Response<std::io::Cursor<Vec<u8>>> {
    Response::from_string(msg)
        .with_status_code(status)
        .with_header(Header::from_bytes("Content-Type", "text/plain; charset=utf-8").unwrap())
}

#[cfg(test)]
pub(crate) mod tests {
    use std::net::TcpStream;

    use super::*;

    thread_local! {
        /// What the mock phone shows: (package in front, text of the node an action targets).
        static SCREEN: std::cell::RefCell<(String, String)> = std::cell::RefCell::new(("com.android.chrome".into(), "Next".into()));
    }

    fn show(package: &str, target: &str) {
        SCREEN.with(|s| *s.borrow_mut() = (package.into(), target.into()));
    }

    /// Grants every permission except `contacts`, and echoes tool calls.
    pub struct Mock;
    impl Platform for Mock {
        fn call(&self, name: &str, args: &Value) -> Result<Value, String> {
            let (package, target) = SCREEN.with(|s| s.borrow().clone());
            match name {
                "_permissions" => Ok(json!({ "overlay": true, "contacts": false, "accessibility": true })),
                // Node 7 is a password field; node 9 belongs to this app's own screen.
                "_screen_context" => Ok(json!({
                    "package": package,
                    "app_label": "App",
                    "own_app": args["args"]["node"] == 9,
                    "fingerprint": format!("{package}|{target}"),
                    "target": { "text": target, "identified": true, "password": args["tool"] == "screen_type" && args["args"]["node"] == 7 },
                })),
                "_approval_show" | "_approval_hide" => Ok(json!({})),
                "screen_screenshot" => Ok(json!({ "image_base64": "QUJD", "mime_type": "image/jpeg", "image_width": 1 })),
                "screen_read" => Ok(json!({ "package": package, "nodes": [{ "id": 0, "text": "code 123 456, card 4111 1111 1111 1111" }] })),
                "device_flashlight" => Err("no flash".into()),
                _ => Ok(json!({ "ran": name, "with": args })),
            }
        }
    }

    pub fn core(test: &str) -> Arc<Core> {
        let dir = std::env::temp_dir().join(format!("phone_mcp_{test}_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        Core::load(dir, Mock)
    }

    fn http(addr: SocketAddr, raw: &str) -> String {
        let mut s = TcpStream::connect(addr).unwrap();
        s.write_all(raw.as_bytes()).unwrap();
        let mut out = String::new();
        s.read_to_string(&mut out).unwrap();
        out
    }

    fn post(addr: SocketAddr, path: &str, extra_headers: &str, body: &str) -> String {
        http(
            addr,
            &format!(
                "POST {path} HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\nContent-Type: application/json\r\n{extra_headers}Content-Length: {}\r\n\r\n{body}",
                body.len()
            ),
        )
    }

    #[test]
    fn http_requires_the_token() {
        let core = core("http");
        let token = core.config().token;
        assert_eq!(token.len(), 48);
        let listener = listen(core.clone(), 0).unwrap();
        let addr = listener.addr;
        assert!(addr.ip().is_loopback());
        let ping = r#"{"jsonrpc":"2.0","id":1,"method":"ping"}"#;
        let auth = format!("Authorization: Bearer {token}\r\n");

        assert!(post(addr, "/mcp", "", ping).starts_with("HTTP/1.1 401"));
        assert!(post(addr, "/mcp", "Authorization: Bearer wrong\r\n", ping).starts_with("HTTP/1.1 401"));
        assert!(post(addr, "/mcp/wrong", "", ping).starts_with("HTTP/1.1 401"));
        assert!(post(addr, "/mcp", &auth, ping).starts_with("HTTP/1.1 200"));
        assert!(post(addr, &format!("/mcp/{token}"), "", ping).starts_with("HTTP/1.1 200"));
        assert!(post(addr, "/mcp", &format!("{auth}Origin: https://evil.example\r\n"), ping).starts_with("HTTP/1.1 403"));
        assert!(post(addr, "/other", &auth, ping).starts_with("HTTP/1.1 404"));
        let r = http(addr, &format!("GET /mcp HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n{auth}\r\n"));
        assert!(r.starts_with("HTTP/1.1 405"), "{r}");
        let r = post(addr, "/mcp", &auth, r#"{"jsonrpc":"2.0","method":"notifications/initialized"}"#);
        assert!(r.starts_with("HTTP/1.1 202"), "{r}");

        // A new token locks the old one out; stopping frees the port.
        core.update(|c| c.token = random_token());
        assert!(post(addr, "/mcp", &auth, ping).starts_with("HTTP/1.1 401"));
        listener.stop();
        assert!(TcpStream::connect(addr).is_err());
    }

    #[test]
    fn checks_run_before_the_tool() {
        let core = core("checks");
        let call = |name: &str, args: Value| core.call_tool(name, args).unwrap();

        assert!(core.call_tool("nope", json!({})).is_none());
        assert_eq!(call("apps_launch", json!({ "package": "a.b" })).unwrap()["ran"], "apps_launch");
        assert!(call("apps_launch", json!({})).unwrap_err().contains("package"));
        assert!(call("contacts_search", json!({ "query": "bob" })).unwrap_err().contains("\"contacts\" is not granted"));
        assert!(call("device_flashlight", json!({ "on": true })).unwrap_err().contains("no flash"));

        core.update(|c| { c.tools.insert("apps_launch".into(), false); });
        assert!(call("apps_launch", json!({ "package": "a.b" })).unwrap_err().contains("turned off"));

        let outcomes: Vec<String> = core.state()["audit"].as_array().unwrap().iter().map(|e| e["outcome"].as_str().unwrap().to_owned()).collect();
        assert_eq!(outcomes, ["refused: tool disabled", "failed", "refused: permission missing", "refused: invalid arguments", "done"]);
        // The log survives a restart.
        let reloaded = Core::load(core.dir.clone(), Mock);
        assert_eq!(reloaded.state()["audit"], core.state()["audit"]);
        assert_eq!(reloaded.config().token, core.config().token);
        assert!(!reloaded.tool_enabled(tools::find("apps_launch").unwrap()));
    }

    /// The id of the approval request a call was answered with.
    fn requested(reply: Value) -> String {
        assert_eq!(reply["confirmation_required"], true, "{reply}");
        reply["approval_id"].as_str().unwrap().to_owned()
    }

    /// The user denies everything still waiting on the phone.
    fn deny_all(core: &Core) {
        // Collected first: the lock must be released before `decide` takes it.
        let ids: Vec<String> = core.approvals.lock().unwrap().keys().cloned().collect();
        ids.iter().for_each(|id| core.decide(id, false));
    }

    fn screen_core(test: &str) -> Arc<Core> {
        let core = core(test);
        core.update(|c| c.screen_control = true);
        show("com.android.chrome", "Next");
        core
    }

    /// The app shows tool and group names from string resources: a new tool needs its strings.
    #[test]
    fn every_tool_has_a_name_in_the_app() {
        let strings = include_str!("../../../android/app/src/main/res/values/strings.xml");
        for t in tools::TOOLS.iter() {
            let group: String = t.group.to_lowercase().chars().map(|c| if c.is_alphanumeric() { c } else { '_' }).collect();
            for key in [format!("tool_{}", t.name), format!("group_{group}")] {
                assert!(strings.contains(&format!("name=\"{key}\"")), "strings.xml lacks {key}");
            }
        }
    }

    #[test]
    fn screen_tools_follow_the_rules() {
        let core = core("screen");
        let call = |name: &str, args: Value| core.call_tool(name, args).unwrap();

        // Off until the user turns the master switch on.
        assert!(call("screen_read", json!({})).unwrap_err().contains("turned off"));
        core.update(|c| c.screen_control = true);

        // Low-risk use does not ask: reading and ordinary taps in an ordinary app, scrolling, going home.
        assert_eq!(call("screen_tap", json!({ "node": 1 })).unwrap()["ran"], "screen_tap");
        assert_eq!(call("screen_scroll", json!({ "direction": "forward" })).unwrap()["ran"], "screen_scroll");
        assert_eq!(call("device_set_volume", json!({ "stream": "music", "level": 3 })).unwrap()["ran"], "device_set_volume");
        // Card numbers are masked everywhere; one-time codes only where they are codes.
        assert_eq!(call("screen_read", json!({})).unwrap()["nodes"][0]["text"], "code 123 456, card •••• •••• •••• 1111");

        // The gaps found in real use: a tap that installs, typing a password, submitting.
        show("com.android.vending", "Installer");
        assert!(call("screen_tap", json!({ "node": 1 })).unwrap()["reason"].as_str().unwrap().contains("install"));
        deny_all(&core);
        show("com.android.chrome", "Next");
        requested(call("screen_type", json!({ "node": 7, "text": "hunter2" })).unwrap());
        deny_all(&core);
        requested(call("screen_type", json!({ "text": "cats", "submit": true })).unwrap());
        deny_all(&core);
        assert!(!core.state()["audit"].to_string().contains("hunter2"), "typed text must not be logged");

        // Sensitive apps: everything asks, except leaving. Authenticators give no screenshot and no codes.
        show("com.x8bit.bitwarden", "Vault");
        // Asking twice for the same thing shows one prompt.
        let id = requested(call("screen_read", json!({})).unwrap());
        assert_eq!(requested(call("screen_read", json!({})).unwrap()), id);
        assert!(call("screen_screenshot", json!({})).unwrap_err().contains("not allowed"));
        // A prompt is up: the assistant cannot touch the screen, so it cannot tap Approve itself.
        assert!(call("screen_global_action", json!({ "action": "notifications" })).unwrap_err().contains("paused"));
        assert!(call("screen_tap", json!({ "x": 500, "y": 300 })).unwrap_err().contains("paused"));
        deny_all(&core);
        requested(call("screen_scroll", json!({ "direction": "forward" })).unwrap());
        deny_all(&core);
        assert_eq!(call("screen_global_action", json!({ "action": "home" })).unwrap()["ran"], "screen_global_action");

        // The app's own screen is refused outright.
        assert!(call("screen_tap", json!({ "node": 9 })).unwrap_err().contains("off limits"));

        // The user sets the level per tool.
        show("com.android.chrome", "Next");
        core.update(|c| {
            c.levels.insert("device_set_volume".into(), Level::Always);
        });
        requested(call("device_set_volume", json!({ "stream": "music", "level": 3 })).unwrap());
    }

    #[test]
    fn only_a_tap_on_the_phone_approves() {
        let core = screen_core("approve");
        show("com.android.vending", "Install");
        let tap = json!({ "node": 1 });
        let with = |id: &str| json!({ "node": 1, "approval_id": id });
        let call = |args: Value| core.call_tool("screen_tap", args).unwrap();

        // The old way no longer exists, and an invented id is worth nothing.
        assert!(call(json!({ "node": 1, "confirm": true })).unwrap_err().contains("only the user can approve"));
        assert!(call(with("0123456789abcdef")).unwrap_err().contains("unknown"));

        // Until the user answers, nothing runs, with or without the id.
        let id = requested(call(tap.clone()).unwrap());
        assert!(call(tap.clone()).unwrap_err().contains("paused"));
        assert_eq!(call(with(&id)).unwrap()["status"], "waiting");

        // Approved on the phone: runs once, without the approval_id among the arguments.
        core.decide(&id, true);
        assert_eq!(call(with(&id)).unwrap()["with"], tap);
        // Reused: refused. A plain retry asks again.
        assert!(call(with(&id)).unwrap_err().contains("already used"));
        let id = requested(call(tap.clone()).unwrap());

        // Denied on the phone.
        core.decide(&id, false);
        assert!(call(with(&id)).unwrap_err().contains("denied"));
        // A decision cannot be changed afterwards, and deciding an unknown id does nothing.
        let id = requested(call(tap.clone()).unwrap());
        core.decide(&id, false);
        core.decide(&id, true);
        core.decide("nope", true);
        assert!(call(with(&id)).unwrap_err().contains("denied"));

        let outcomes: Vec<String> = core.state()["audit"].as_array().unwrap().iter().map(|e| e["outcome"].as_str().unwrap().to_owned()).collect();
        for expected in ["approval requested", "approval pending", "approved by the user", "done", "denied by the user", "refused: denied by the user", "refused: self-approval"] {
            assert!(outcomes.iter().any(|o| o == expected), "{expected} missing from {outcomes:?}");
        }
        let entry = &core.state()["audit"][0];
        assert_eq!((entry["app"].as_str(), entry["target"].as_str()), (Some("com.android.vending"), Some("Install")));
    }

    #[test]
    fn an_approval_fits_one_call_on_one_screen_for_a_minute() {
        let core = screen_core("bound");
        show("com.android.vending", "Install");
        let call = |args: Value| core.call_tool("screen_tap", args).unwrap();
        let ask_and_approve = || {
            let id = requested(call(json!({ "node": 1 })).unwrap());
            core.decide(&id, true);
            id
        };

        // Other arguments: the approval is cancelled and the user is asked about the new call.
        let id = ask_and_approve();
        let other = requested(call(json!({ "node": 2, "approval_id": id })).unwrap());
        assert_ne!(other, id);
        core.decide(&other, false);
        assert!(call(json!({ "node": 1, "approval_id": id })).unwrap_err().contains("unknown"));

        // The screen changed between the request and the action: same.
        let id = ask_and_approve();
        show("com.android.vending", "Buy 9,99 €");
        let again = requested(call(json!({ "node": 1, "approval_id": id })).unwrap());
        assert_ne!(again, id);
        core.decide(&again, false);

        // Another app came to the front: same.
        show("com.android.vending", "Install");
        let id = ask_and_approve();
        show("com.other.store", "Install");
        let again = requested(call(json!({ "node": 1, "approval_id": id })).unwrap());
        core.decide(&again, false);

        // Expired before the user answered, and expired after: both are gone, and logged.
        show("com.android.vending", "Install");
        let unanswered = requested(call(json!({ "node": 1 })).unwrap());
        let old = Instant::now() - APPROVAL_TTL - Duration::from_secs(1);
        core.approvals.lock().unwrap().get_mut(&unanswered).unwrap().asked = old;
        core.decide(&unanswered, true); // too late
        assert!(call(json!({ "node": 1, "approval_id": unanswered })).unwrap_err().contains("expired"));
        let unused = ask_and_approve();
        core.approvals.lock().unwrap().get_mut(&unused).unwrap().asked = old;
        assert!(call(json!({ "node": 1, "approval_id": unused })).unwrap_err().contains("expired"));
        let audit = core.state()["audit"].to_string();
        assert!(audit.contains("approval expired: no answer") && audit.contains("approval expired: not used"), "{audit}");
    }
}
