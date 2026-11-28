# Contributing

Bug reports and pull requests are welcome. For a security problem, see [SECURITY.md](SECURITY.md) instead of
opening an issue.

## Before you open a pull request

```sh
cargo test                                   # the Rust core
cd android && ./gradlew assembleDebug        # the app builds
cargo run -p phone_mcp --example tools_md > TOOLS.md   # if you touched the tool registry
```

Then try the change on a real phone. Much of this app depends on behaviour that differs between Android
versions and manufacturers, so say in the pull request which phone and Android version you tested on.

## How the code is organised

- `crates/phone_mcp`: everything that decides (protocol, tool registry, validation, approvals, sensitivity
  rules, audit log). No Android code, so it is unit-tested on the PC. Rules about what needs approval or what is
  masked belong here, with a test.
- `crates/phone_android`: the JNI bridge and the tunnel. JSON in, JSON out.
- `android/`: Kotlin that only talks to Android, one module per capability under `caps/`.

Adding a tool: one entry in `crates/phone_mcp/src/tools.rs`, one branch in a Kotlin module, a `tool_<name>`
string in every language, and for a new permission one line in `Permissions.kt`.

## Translations

Native speakers: reviewing a translation is one of the most useful contributions. The texts were machine-made.

- One file per language: `android/app/src/main/res/values-<code>/strings.xml`. English, the reference, is in
  `values/strings.xml`.
- Start with the `approval` block (the request to approve or deny an action, and the `reason_…` sentences).
  It protects the user, so it must be clear and exact, not literal.
- Keep placeholders such as `%1$s` as they are, and do not translate `Unchained Droid`, `MCP`, `Exposr`, `URL`,
  `PIN`, or tool names like `screen_tap`.
- Use the wording your phone's own settings use for the same things (permissions, accessibility, notifications).
- To add a language, copy `values/strings.xml` to a new `values-<code>` folder and translate every string.

The release build (`./gradlew assembleRelease`, also run by CI) fails if a string is missing in any language,
left over, or has different placeholders, and `cargo test` fails if a tool has no name in the app.

## Ground rules

- No root, no Shizuku, no developer options: everything must work on a stock phone.
- Prefer a structured tool that calls an Android API over driving the screen.
- A tool that changes or reveals something sensitive needs an approval level, and a test for the rule.
- Never weaken the approval path: nothing an MCP client sends may grant an approval.
- Ask before adding a dependency.
- Icons are generated: edit `docs/logo.svg`, then run `python3 scripts/make-icons.py`. Never edit the
  `ic_launcher_*` or `ic_notification` drawables by hand.
- No user-facing text in Kotlin code: put it in `strings.xml`, in every language.
- Comments and identifiers in English. New source files start with the GPL header used in the others.

By contributing, you agree that your contribution is licensed under the GNU General Public License v3.0.
