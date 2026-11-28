# Security policy

Unchained Droid gives an AI assistant access to a phone, so security reports are taken seriously.

## Reporting a vulnerability

Please report it **privately**, not in a public issue:

1. Open <https://github.com/Gallifree/unchained-droid/security/advisories/new>
   (the repository's **Security** tab → **Report a vulnerability**).
2. Describe what an attacker can do, how to reproduce it, and the app version, phone model and Android version.

You should get an answer within a week. Please give us reasonable time to fix the problem before you publish
details. There is no bug bounty.

## What counts

Anything that breaks a promise of the [security model](README.md#security-model), for example:

- running a tool without the access token, or from a web page;
- getting a sensitive action to run without the user's tap on Approve, or reusing or forging an approval;
- an MCP client, or content shown on screen, changing the app's own settings, token or approval levels;
- reading the content of a password field, a masked card number or a one-time code;
- another app on the phone reaching the server's internals (exported components, intents).

## What does not

- An assistant that the user connected reading what the enabled tools are meant to return.
- A model being talked into something by text on the screen (prompt injection), as long as the approval rules
  still hold. Reports of sensitive actions that the default rules fail to catch are welcome as ordinary issues.
- Problems that need root, an unlocked bootloader or physical access to an unlocked phone.

## Supported versions

Only the latest version on `main` is supported.
