// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

//! What needs the user's approval, and what is never returned.
//!
//! - [`classify`]: is this screen action sensitive (app in front, what the
//!   target says it does, where the text goes)?
//! - [`redact`]: mask card numbers, and one-time codes in authenticator apps.
//!
//! Pure functions over JSON, so the rules are unit-tested on the PC.

use serde::{Deserialize, Serialize};
use serde_json::Value;

/// When a tool asks the user for approval. Per tool, changeable in the app.
#[derive(Clone, Copy, PartialEq, Debug, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Level {
    Never,
    /// Screen tools only: when [`classify`] finds the call sensitive.
    Auto,
    Always,
}

/// Default list of sensitive apps: fragments of package names, by category.
/// Any reading or action inside them needs approval.
pub const SENSITIVE_APPS: &[&str] = &[
    // Banking
    "bank", "banque", "banxo", "bourso", "revolut", "n26", "creditagricole", "societegenerale", "bnpparibas", "caisse", "fr.lcl", "fortuneo", "qonto",
    // Payment and wallets
    "paypal", "wallet", "spay", "pay.", "lydia", "wero", "paylib", "sumup", "stripe",
    // Password managers
    "bitwarden", "keepass", "1password", "lastpass", "dashlane", "proton.pass", "password",
    // Authenticators
    "authenticator", "authy", "aegis", "otp", "2fa",
    // Identity and government
    "gouv", "franceconnect", "identite", "impots", "ameli", "gov.", "digid",
    // System: installing packages, permission dialogs, settings (security, accessibility, this app's access)
    "packageinstaller", "permissioncontroller", "com.android.settings", "securitycenter", "devicesecurity",
];

/// Apps whose screens show one-time codes: digit runs are masked and screenshots refused. Not configurable.
const OTP_APPS: &[&str] = &["authenticator", "authy", "aegis", "otp", "2fa", "bitwarden", "keepass", "1password"];

/// Word starts (English and French, accents removed) that mark a button as
/// committing something: install, buy, send, delete, sign in, allow, capture…
const ACTION_STARTS: &[&str] = &[
    "install", "uninstall", "desinstall", "buy", "purchas", "achet", "achat", "pay", "paie", "order", "command", "checkout",
    "subscri", "abonn", "send", "envoy", "envoi", "post", "publish", "publie", "share", "partag", "delete", "supprim", "remove",
    "retir", "enlev", "login", "logout", "signin", "signout", "connexion", "deconn", "allow", "autoris", "grant", "accord",
    "accept", "agree", "confirm", "valid", "approve", "approuv", "transfer", "virement",
    "shutter", "declench", "capture", "record", "enregistr",
];
const ACTION_PHRASES: &[&str] = &[
    "sign in", "sign out", "sign up", "log in", "log out", "se connecter", "se deconnecter", "take photo", "take picture",
    "prendre une photo", "prendre la photo",
];

/// Marks of a field that takes a secret: password, PIN, card or bank details.
const SECRET_WORDS: &[&str] = &["pin", "cvv", "cvc", "iban", "otp", "mdp"];
const SECRET_STARTS: &[&str] = &["password", "passwd", "passcode", "passphrase", "card", "carte", "credit"];
const SECRET_PHRASES: &[&str] = &["mot de passe", "code secret", "security code", "code de securite"];

/// Lowercase, French accents removed, everything else that is not a letter or digit turned into a space.
fn normalize(text: &str) -> String {
    text.to_lowercase()
        .chars()
        .map(|c| match c {
            'à' | 'â' | 'ä' => 'a',
            'é' | 'è' | 'ê' | 'ë' => 'e',
            'î' | 'ï' => 'i',
            'ô' | 'ö' => 'o',
            'ù' | 'û' | 'ü' => 'u',
            'ç' => 'c',
            c if c.is_alphanumeric() => c,
            _ => ' ',
        })
        .collect()
}

/// The first of the given marks found in `text`: a whole word, the start of a word, or a phrase.
fn find_mark(text: &str, words: &[&'static str], starts: &[&'static str], phrases: &[&'static str]) -> Option<&'static str> {
    let text = normalize(text);
    let spaced = format!(" {} ", text.split_whitespace().collect::<Vec<_>>().join(" "));
    phrases.iter().find(|p| spaced.contains(&format!(" {p} "))).copied().or_else(|| {
        text.split_whitespace().find_map(|token| {
            words.iter().find(|w| token == **w).or_else(|| starts.iter().find(|s| token.starts_with(**s))).copied()
        })
    })
}

pub fn app_matches(package: &str, fragments: &[impl AsRef<str>]) -> bool {
    let package = package.to_lowercase();
    fragments.iter().any(|f| !f.as_ref().is_empty() && package.contains(&f.as_ref().to_lowercase()))
}

pub fn is_otp_app(package: &str) -> bool {
    app_matches(package, OTP_APPS)
}

/// Why a call needs the user's approval. The assistant gets the English
/// sentence ([`std::fmt::Display`]); the phone shows the user the same reason
/// in their language, from `code` (string `reason_<code>`) and `detail`.
#[derive(Debug, PartialEq)]
pub struct Reason {
    pub code: &'static str,
    /// The package or the word that triggered it, when there is one.
    pub detail: String,
}

impl Reason {
    pub fn new(code: &'static str, detail: &str) -> Option<Reason> {
        Some(Reason { code, detail: detail.to_owned() })
    }
}

impl std::fmt::Display for Reason {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let detail = &self.detail;
        match self.code {
            "sensitive_app" => write!(f, "{detail} is in your list of sensitive apps"),
            "action" => write!(f, "the target looks like a \"{detail}\" action"),
            "unidentified" => write!(f, "the target of this tap cannot be identified"),
            "secret_field" => write!(f, "the text goes into a password, PIN or payment field"),
            "submit" => write!(f, "the text is submitted right away"),
            _ => write!(f, "you chose to approve every use of this tool"),
        }
    }
}

/// Why a screen tool call needs the user's approval, or `None`.
///
/// `context` comes from the phone (`_screen_context`): `package` in front, and
/// for actions the `target` node (`text`, `description`, `view_id`, `hint`,
/// `password`, `identified`), found by node id or by what lies under the point.
pub fn classify(tool: &str, args: &Value, context: &Value, sensitive_apps: &[String]) -> Option<Reason> {
    let package = context["package"].as_str().unwrap_or_default();
    if app_matches(package, sensitive_apps) {
        return Reason::new("sensitive_app", package);
    }
    let target = &context["target"];
    let said = ["text", "description", "view_id", "hint"].map(|k| target[k].as_str().unwrap_or_default()).join(" ");
    match tool {
        "screen_type" => {
            if target["password"] == true || find_mark(&said, SECRET_WORDS, SECRET_STARTS, SECRET_PHRASES).is_some() {
                Reason::new("secret_field", "")
            } else if args["submit"] == true {
                Reason::new("submit", "")
            } else {
                None
            }
        }
        "screen_tap" | "screen_swipe" => match find_mark(&said, &[], ACTION_STARTS, ACTION_PHRASES) {
            Some(mark) => Reason::new("action", mark),
            // A swipe on an unnamed area is a scroll; a tap on one could be anything.
            None if tool == "screen_tap" && target["identified"] != true => Reason::new("unidentified", ""),
            None => None,
        },
        _ => None,
    }
}

/// Mask what must never leave the phone, in every string of a tool result:
/// card numbers (all but the last 4 digits), and with `otp` any 6 to 8 digit code.
pub fn redact(value: &mut Value, otp: bool) {
    match value {
        Value::String(s) => *s = mask_digits(s, otp),
        Value::Array(items) => items.iter_mut().for_each(|v| redact(v, otp)),
        Value::Object(map) => map.values_mut().for_each(|v| redact(v, otp)),
        _ => {}
    }
}

fn mask_digits(text: &str, otp: bool) -> String {
    let mut chars: Vec<char> = text.chars().collect();
    let mut i = 0;
    while i < chars.len() {
        if !chars[i].is_ascii_digit() {
            i += 1;
            continue;
        }
        // A run: digits, possibly in groups split by one space or dash ("4111 1111 …", "123 456").
        let mut digits = vec![i];
        let mut end = i + 1;
        while end < chars.len() {
            if chars[end].is_ascii_digit() {
                digits.push(end);
            } else if !(matches!(chars[end], ' ' | '-' | '\u{a0}') && chars.get(end + 1).is_some_and(char::is_ascii_digit)) {
                break;
            }
            end += 1;
        }
        let value: Vec<u32> = digits.iter().map(|&d| chars[d].to_digit(10).unwrap()).collect();
        let keep = if (13..=19).contains(&value.len()) && luhn(&value) {
            Some(4)
        } else if otp && (6..=8).contains(&value.len()) {
            Some(0)
        } else {
            None
        };
        if let Some(keep) = keep {
            digits[..digits.len() - keep].iter().for_each(|&d| chars[d] = '•');
        }
        i = end;
    }
    chars.into_iter().collect()
}

/// Checksum of payment card numbers: keeps phone numbers and ids readable.
fn luhn(digits: &[u32]) -> bool {
    let sum: u32 = digits.iter().rev().enumerate().map(|(i, &d)| if i % 2 == 1 { (d * 2) % 10 + (d * 2) / 10 } else { d }).sum();
    sum % 10 == 0
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::*;

    fn ask(tool: &str, args: Value, package: &str, target: Value) -> Option<Reason> {
        let apps: Vec<String> = SENSITIVE_APPS.iter().map(|s| s.to_string()).collect();
        classify(tool, &args, &json!({ "package": package, "target": target }), &apps)
    }

    fn button(text: &str) -> Value {
        json!({ "text": text, "identified": true })
    }

    #[test]
    fn sensitive_apps_ask_for_everything() {
        for package in ["com.x8bit.bitwarden", "fr.banquepopulaire.cyberplus", "com.google.android.packageinstaller", "com.android.settings", "fr.gouv.finances.smartphone.android"] {
            for tool in ["screen_read", "screen_screenshot", "screen_scroll", "screen_tap", "screen_swipe", "screen_type"] {
                assert!(ask(tool, json!({}), package, button("OK")).is_some(), "{tool} in {package}");
            }
        }
        assert_eq!(ask("screen_read", json!({}), "com.android.chrome", Value::Null), None);
        assert_eq!(ask("screen_scroll", json!({}), "com.android.vending", button("Install")), None);
    }

    #[test]
    fn committing_taps_ask_in_any_app() {
        // The two gaps seen in real use: Play Store install and the camera shutter, in both languages.
        for text in ["Install", "Installer", "Désinstaller", "Buy now", "Acheter", "Payer 12,99 €", "Commander", "S'abonner", "Send", "Envoyer",
            "Publier", "Share", "Supprimer", "Remove", "Sign in", "Se connecter", "Log out", "Autoriser", "Allow", "J'accepte les conditions",
            "Shutter", "Prendre une photo", "Approve"]
        {
            assert!(ask("screen_tap", json!({ "node": 3 }), "com.android.vending", button(text)).is_some(), "{text}");
        }
        // Found through the view id or the description as well.
        assert!(ask("screen_tap", json!({ "x": 1, "y": 2 }), "com.sec.android.app.camera", json!({ "view_id": "shutter_button", "identified": true })).is_some());
        assert!(ask("screen_swipe", json!({}), "com.shop", json!({ "description": "Slide to pay", "identified": true })).is_some());
        // Ordinary navigation does not ask, so that approvals keep their meaning.
        for text in ["Search", "Rechercher", "Next", "Suivant", "Open", "Ouvrir", "Menu", "Wi-Fi"] {
            assert_eq!(ask("screen_tap", json!({ "node": 3 }), "com.android.chrome", button(text)), None, "{text}");
        }
        // A tap on something that says nothing about itself cannot be judged: ask. A swipe there is a scroll.
        assert!(ask("screen_tap", json!({ "x": 5, "y": 5 }), "com.game", json!({ "identified": false })).is_some());
        assert!(ask("screen_tap", json!({ "x": 5, "y": 5 }), "com.game", Value::Null).is_some());
        assert_eq!(ask("screen_swipe", json!({}), "com.game", json!({ "identified": false })), None);
    }

    #[test]
    fn typing_secrets_or_submitting_asks() {
        let field = |hint: &str| json!({ "hint": hint, "identified": true });
        assert_eq!(ask("screen_type", json!({ "text": "cats" }), "com.android.chrome", field("Search or type URL")), None);
        assert!(ask("screen_type", json!({ "text": "cats", "submit": true }), "com.android.chrome", field("Search")).is_some());
        assert!(ask("screen_type", json!({ "text": "x" }), "com.shop", json!({ "password": true })).is_some());
        for hint in ["PIN", "Code PIN", "Mot de passe", "Card number", "Numéro de carte", "CVV", "IBAN"] {
            assert!(ask("screen_type", json!({ "text": "1" }), "com.shop", field(hint)).is_some(), "{hint}");
        }
        assert_eq!(ask("screen_type", json!({ "text": "1" }), "com.pinterest", field("Pinterest search")), None);
    }

    #[test]
    fn secrets_are_masked() {
        let mut screen = json!({ "nodes": [
            { "text": "Card 4111 1111 1111 1111 exp 12/29", "bounds": [0, 0, 1080, 2520] },
            { "text": "Call 0612345678 or order 1234567890123" },
            { "description": "123 456" },
        ]});
        redact(&mut screen, false);
        assert_eq!(screen["nodes"][0]["text"], "Card •••• •••• •••• 1111 exp 12/29");
        assert_eq!(screen["nodes"][0]["bounds"][2], 1080);
        // Not card numbers (checksum fails), and codes are only masked in authenticator apps.
        assert_eq!(screen["nodes"][1]["text"], "Call 0612345678 or order 1234567890123");
        assert_eq!(screen["nodes"][2]["description"], "123 456");
        redact(&mut screen, true);
        assert_eq!(screen["nodes"][2]["description"], "••• •••");
        assert!(is_otp_app("com.google.android.apps.authenticator2") && !is_otp_app("com.android.chrome"));
    }
}
