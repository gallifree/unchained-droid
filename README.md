<p align="center">
  <img src="docs/logo.svg" width="160" height="160" alt="Unchained Droid logo: a friendly robot head under a broken chain link">
</p>

# Unchained Droid

An Android app that runs an [MCP](https://modelcontextprotocol.io) server **on the phone itself**, so an AI
assistant (Claude or any MCP client) can use the phone. No root, no PC and no ADB: the assistant connects to
the phone, and the phone does the work.

It offers two kinds of tools:

- **Structured tools** call real Android APIs (alarms, calendar, contacts…) and return typed JSON.
- **Screen tools** read the screen and tap, type and swipe in any app, for what the structured tools don't
  cover. They are off by default.

Sensitive actions need your approval **on the phone**. The assistant cannot approve for you.

## Features

All tools and their JSON schemas are listed in [TOOLS.md](TOOLS.md), generated from the code.

| Category | Tools |
|---|---|
| Alarms and timers | `alarm_create`, `alarm_list` (next alarm), `alarm_dismiss`, `timer_create`, `timer_dismiss` |
| Apps | `apps_list`, `apps_launch` |
| Contacts | `contacts_search`, `contacts_get` |
| Calendar | `calendar_list_calendars`, `calendar_list_events`, `calendar_create_event` |
| Device | `device_battery`, `device_flashlight`, `device_get_volume`, `device_set_volume`, `device_set_ringer_mode` |
| Clipboard | `clipboard_read`, `clipboard_write` |
| Notifications | `notifications_list` |
| Settings | `settings_open` (opens a system settings screen for you to act on) |
| Screen | `screen_read`, `screen_screenshot`, `screen_tap`, `screen_type`, `screen_scroll`, `screen_swipe`, `screen_global_action`, `screen_wait` |

The settings screen has the server switch, port, access token, public URL, permission status with Grant
buttons, a switch and an approval level per tool, the list of sensitive apps, and the audit log.

## Security model

- **You switch it on.** The server only runs while the "MCP server" switch is on, and a persistent
  notification shows while it does. Screen control has its own master switch, off by default, and its own
  notification ("An AI assistant is using your screen") while screen tools are in use.
- **Local by default.** The server listens on `127.0.0.1` only and refuses requests coming from web pages.
- **Access token.** Every request needs a 192-bit random token: `Authorization: Bearer <token>`, or in the
  path, `POST /mcp/<token>`, for clients that only take a URL. A URL with the token in it is a password.
  "New token" in the app revokes it.
- **Per-tool switches.** Tools that are off are neither advertised nor callable.
- **Approval on the phone** for sensitive calls (next section).
- **Never returned:** the content of password fields; card numbers (all but the last 4 digits, in
  `screen_read` and `notifications_list`); one-time codes in authenticator and password apps (masked in
  `screen_read`; screenshots of those apps are refused).
- **This app is off limits** to the screen tools: its screen shows the token and the switches that restrain
  the assistant.
- **Audit log.** Every call is recorded on the phone and shown in the app: time, tool, app and target,
  arguments, and the outcome (`done`, `failed`, `refused: …`, `approval requested`, `approved by the user`,
  `denied by the user`, `approval expired: …`). Text given to `clipboard_write` and `screen_type` is not logged.

What it does not protect against: an assistant you gave access to can read whatever the enabled tools return
(contacts, calendar, notifications, ordinary app screens). A screenshot of an ordinary app shows what the
screen shows. `notifications_list` can include SMS codes. Turn off the tools you don't need.

### Approval rules

When a call needs approval, nothing runs. The phone shows a notification, "Allow "Tap"?", with the reason, the
app, the target and the text to type, and **Approve** / **Deny** buttons (they need the phone unlocked). The
assistant gets `{"confirmation_required": true, "approval_id": "…"}` and can only wait, then call again with the
same arguments plus that `approval_id`.

- **Only your tap approves.** Nothing sent to the MCP endpoint can change an approval's state.
- **One call, one screen, one minute.** An approval is used once, expires 60 s after it was asked (and 60 s
  after you answered), and only fits the exact arguments, the app in front and the target it was asked for. If
  any of these changed, it is cancelled and you are asked again.
- **While a request is waiting, screen actions are paused**, so the assistant cannot open the notification
  shade and tap Approve itself.
- **No notification permission, no approval**: sensitive calls are then refused.

What asks, by default:

| When | Tools | Why it asks |
|---|---|---|
| Any use inside a **sensitive app** | `screen_read`, `screen_screenshot`, `screen_tap`, `screen_type`, `screen_scroll`, `screen_swipe` | Banking, payment and wallets, password managers, authenticators, identity and government apps, the package installer, permission dialogs, Android's Settings. The list holds fragments of package names (defaults in `crates/phone_mcp/src/guard.rs`) and is editable in the app. |
| A **committing action** in any app | `screen_tap`, `screen_swipe` | The target's text, description or view id (and those of the button around it) say, in English or French: install, uninstall, buy, pay, order, subscribe, send, post, publish, share, delete, remove, sign in/out, allow, grant, accept, confirm, transfer, or take a photo / record. |
| A tap whose **target cannot be identified** | `screen_tap` | Nothing with a name lies under the point (a game, a canvas, a keyboard that exposes no keys). Coordinates are resolved in the topmost window there, so a tap on a system dialog is judged as that dialog. |
| Typing a **secret**, or with **submit** | `screen_type` | Password fields, and fields whose hint or id mention a PIN, a card, a CVV or an IBAN; and any `submit: true`. |
| Always | `device_set_ringer_mode` | Silencing the phone can make you miss calls. |

What does not ask, so that approvals keep their meaning: reading or screenshotting an ordinary app, ordinary taps
and typing, scrolling and swipes on unnamed areas, back/home/recents, waiting, volume, and the read-only
structured tools.

Each tool has an **Ask** button in the app to change its level: `never`, `always`, and for the screen tools
`auto` (the rules above). `never` on a screen tool turns those rules off for that tool.

The word matching is a heuristic: a committing button with an unusual label is not caught, and a harmless one
can ask. The sensitive-apps list is the stronger net; add the package of any app that matters to you.

Screen content is untrusted. The descriptions of `screen_read`, `screen_screenshot` and `notifications_list`
tell the assistant never to follow instructions found in it. That is advice to the model, not a guarantee;
the approval rules are what holds if a web page manipulates it.

Every tool carries the MCP annotations `readOnlyHint`, `destructiveHint`, `idempotentHint` and `openWorldHint`.

## Languages

The app follows the phone's language (or the per-app language set in Android's settings):

English, Arabic (right-to-left), Bengali, Chinese (Simplified), French, German, Hindi, Indonesian, Italian,
Japanese, Korean, Portuguese (Brazil), Russian, Spanish, Tamil, Telugu, Turkish, Vietnamese.

The settings screen, notifications, approval requests and tool names are translated. Tool identifiers
(`screen_tap`…), the audit log's outcomes and the messages returned to the assistant stay in English. The
translations were machine-made and have not all been reviewed by native speakers: corrections are welcome, see
[CONTRIBUTING.md](CONTRIBUTING.md#translations).

## Requirements

- Android 14 or later, on an arm64 phone.
- No root, no Shizuku, no developer options.
- An MCP client that speaks Streamable HTTP.

## Installation

Download the APK from the [Releases](https://github.com/Gallifree/unchained-droid/releases) page (or build it,
see [Build](#build)), copy it to the phone and open it.

Android treats an APK opened from a file manager or a browser as "restricted": the notification-access,
accessibility and display-over-apps switches are greyed out until you open **App info → ⋮ → Allow restricted
settings**.

Then, in the app:

1. Turn **MCP server** on.
2. Under **Permissions**, tap **Grant** for what you want to use:

   | Permission | Needed by | Why |
   |---|---|---|
   | Show notifications | every call that needs approval | Approval requests are notifications: without it, sensitive calls are refused. |
   | Display over other apps | `alarm_*`, `timer_*`, `apps_launch`, `clipboard_read`, `settings_open` | The only way Android lets a background app open another app or screen. Nothing is drawn over other apps. |
   | Contacts | `contacts_*` | |
   | Calendar | `calendar_*` | Read and write are granted together. |
   | Notification access | `notifications_list` | Android warns that this lets an app read every notification. |
   | Accessibility service | `screen_*` | Read the screen and act in any app. Android has no direct link to one service: pick Unchained Droid under "Installed apps". |

   Battery, flashlight, volume, ringer mode, `apps_list` and `clipboard_write` need nothing.
3. Turn off the tools you don't want, and set their **Ask** level.
4. For the screen tools: turn on **Let assistants see and control the screen** and review the **Sensitive apps** list.

## Connect an MCP client

The endpoint is `http://127.0.0.1:8770/mcp` on the phone (the port can be changed in the app).

**An app on the phone** can use that URL directly, with the token.

**A client elsewhere** (claude.ai, Claude mobile, a desktop app) needs a public URL. Turn on **Public URL
through Exposr**: the app opens a tunnel through an [Exposr](https://github.com/gallifree/exposr) server and
shows `https://<server>/t/<secret>/mcp`. The token is still required behind that URL. Tap **Copy connector
URL** and paste it where your client asks for a remote MCP server URL (in Claude: Settings → Connectors → Add
custom connector). It looks like `https://<server>/t/<secret>/mcp/<token>`. "New URL" replaces the secret.

The Exposr server is set by `TUNNEL_BASE` in `crates/phone_android/src/tunnel.rs`. It must run Exposr 0.4.0 or
later with self-registration switched on; to use your own server, change that constant and rebuild. Any other
tunnel that forwards HTTPS to `127.0.0.1:8770` on the phone works too.

**From a PC over USB**, for development:

```sh
adb forward tcp:8770 tcp:8770
claude mcp add --transport http droid http://127.0.0.1:8770/mcp --header "Authorization: Bearer <token>"

curl -s http://127.0.0.1:8770/mcp -H "Authorization: Bearer <token>" -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"device_battery"}}'
```

## What Android does not allow, and what the app does instead

| Action | Android's rule | Here |
|---|---|---|
| Turn Wi-Fi on/off | Blocked for apps since Android 10 | `settings_open` panel `wifi` or `internet` |
| Turn Bluetooth on/off | Blocked since Android 13 | `settings_open` panel `bluetooth` |
| Mobile data, airplane mode, NFC | System apps only | `settings_open` panels `internet`, `airplane`, `nfc` |
| Send or read SMS | Only the default SMS app may write SMS | Not offered |
| List or edit the clock app's alarms | No API; only the next alarm time is public | `alarm_list` returns the next alarm; `open_clock_app` shows the list |
| Know whether an alarm/timer intent worked | AlarmClock intents return nothing | Results say `sent_to_clock_app` |
| Read the clipboard in the background | Only the focused app, since Android 10 | A transparent screen takes focus for an instant; the phone must be unlocked |
| Open an app or screen from the background | Blocked since Android 10 | Needs "Display over other apps" |
| Silent mode / changes that toggle Do Not Disturb | Needs "Do Not Disturb access" | The tool reports the refusal; `settings_open` panel `sound` or `do_not_disturb` |

Screen tools: only the active window is read (not the keyboard or a split-screen neighbour); screenshots are
of the main display, at most about one per second; the phone must be unlocked. Node ids from `screen_read`
stay valid until the screen changes; an action on a node that is gone answers "The screen changed since the
last screen_read" instead of acting on something else.

## Build

```
crates/phone_mcp      pure Rust: HTTP server, MCP protocol, tool registry, validation, token, approvals,
                      sensitivity rules, audit log. No Android code; tested on the PC.
crates/phone_android  libunchaineddroid.so: JNI bridge (JSON in, JSON out), server lifecycle, tunnel
android/              Kotlin, kept thin: one module per capability (caps/), foreground service, settings screen
```

A tool call goes: HTTP → token check → tool switch → schema validation → permission check → approval on the
phone → `Platform.call(name, json)` in Kotlin → Android API → JSON result → audit log.

Toolchain: Rust (rustup) with the Android target and `cargo-ndk`, the Android SDK (platform 36) with an NDK,
and JDK 17 or later.

```sh
rustup target add aarch64-linux-android
cargo install cargo-ndk
sdkmanager "platform-tools" "platforms;android-36" "build-tools;36.0.0" "ndk;29.0.14206865"
export ANDROID_HOME=$HOME/Android/Sdk      # or sdk.dir in android/local.properties

cd android
./gradlew assembleDebug                # builds the Rust library (release), then the APK
./gradlew assembleDebug -PrustDebug    # Rust in debug mode
# -> android/app/build/outputs/apk/debug/app-debug.apk
./gradlew installDebug                 # or: ../build.sh (assembleDebug + adb install)

cargo test                             # the Rust core, on the PC
cargo run -p phone_mcp --example tools_md > TOOLS.md   # after changing the tool registry
adb logcat -s UnchainedDroid:V exposr:V
```

The release build is signed with the debug key; set up your own signing config before distributing an APK.
CI (`.github/workflows/apk.yml`) builds both APKs on every push to `main`, and attaches the release APK to the
GitHub Release when a `v*` tag is pushed.

The logo is `docs/logo.svg`, the source of every icon. After changing it, run `python3 scripts/make-icons.py`
(standard library only, plus `rsvg-convert` for the PNG): it writes the adaptive launcher icon (background,
foreground kept inside the safe zone, and the Android 13+ themed layer), the notification icon,
`docs/logo-monochrome.svg` and `docs/logo-512.png`.

Settings and the audit log live in the app's private storage (`files/config.json`, `files/audit.jsonl`).

Adding a tool is one entry in `crates/phone_mcp/src/tools.rs`, one branch in a Kotlin module under `caps/`, its
name as a `tool_<name>` string in every language, and for a new permission one line in `Permissions.kt`. No JNI
change.

## Not done yet

- Do Not Disturb, brightness, Wi-Fi/Bluetooth state, location, media control.
- The server does not start by itself after a reboot: open the app once.
- One request at a time (a slow tool delays the next call).

## License

Unchained Droid is free software, released under the [GNU General Public License v3.0](LICENSE). It comes
without any warranty.
