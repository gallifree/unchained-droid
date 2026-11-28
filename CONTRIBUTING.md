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

Adding a tool: one entry in `crates/phone_mcp/src/tools.rs`, one branch in a Kotlin module, and for a new
permission one line in `Permissions.kt`.

## Ground rules

- No root, no Shizuku, no developer options: everything must work on a stock phone.
- Prefer a structured tool that calls an Android API over driving the screen.
- A tool that changes or reveals something sensitive needs an approval level, and a test for the rule.
- Never weaken the approval path: nothing an MCP client sends may grant an approval.
- Ask before adding a dependency.
- Comments and identifiers in English. New source files start with the GPL header used in the others.

By contributing, you agree that your contribution is licensed under the GNU General Public License v3.0.
