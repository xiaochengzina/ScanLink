//! WMS label codec: RC4 stream cipher over Base32 (RFC 4648 alphabet, unpadded).
//! Ported from http://driftlet.cn/obf.js — keep byte-for-byte compatible.

use std::collections::HashMap;

pub const ALPHA: &[u8; 32] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
pub const SALT: &str = "wms-label-v1";
pub const DEFAULT_KEY: &str = "wms-label-default";

pub fn labels() -> HashMap<&'static str, &'static str> {
    HashMap::from([
        ("S", "序列号"),
        ("P", "价格"),
        ("D", "入库日期"),
        ("M", "型号"),
        ("C", "CPU"),
        ("G", "显卡"),
        ("F", "配置"),
        ("R", "回收人"),
        ("N", "备注"),
    ])
}

fn rc4_xor(data: &[u8], key: &[u8]) -> Vec<u8> {
    let mut s: Vec<u8> = (0u8..=255).collect();
    let mut j: usize = 0;
    for i in 0..256 {
        j = (j + s[i] as usize + key[i % key.len()] as usize) & 0xff;
        s.swap(i, j);
    }
    let mut out = vec![0u8; data.len()];
    let mut a: usize = 0;
    let mut b: usize = 0;
    for (k, byte) in data.iter().enumerate() {
        a = (a + 1) & 0xff;
        b = (b + s[a] as usize) & 0xff;
        s.swap(a, b);
        out[k] = byte ^ s[(s[a] as usize + s[b] as usize) & 0xff];
    }
    out
}

fn key_bytes(key: &str) -> Vec<u8> {
    let raw = format!("{SALT}\u{0}{key}").into_bytes();
    rc4_xor(&raw, &raw)
}

// b32/encrypt mirror the upstream API; the receiving side only needs the
// decode half, but keeping both lets the conformance suite assert round-trips.
#[allow(dead_code)]
pub fn b32(bytes: &[u8]) -> String {
    let mut bits = 0usize;
    let mut acc: u32 = 0;
    let mut out = String::new();
    for byte in bytes {
        acc = (acc << 8) | *byte as u32;
        bits += 8;
        while bits >= 5 {
            out.push(ALPHA[((acc >> (bits - 5)) & 31) as usize] as char);
            bits -= 5;
        }
    }
    if bits > 0 {
        out.push(ALPHA[((acc << (5 - bits)) & 31) as usize] as char);
    }
    out
}

pub fn unb32(text: &str) -> Vec<u8> {
    let mut bits = 0usize;
    let mut acc: u32 = 0;
    let mut out = Vec::new();
    for ch in text.to_uppercase().chars() {
        let position = ALPHA.iter().position(|a| *a as char == ch);
        let Some(value) = position else { continue };
        acc = (acc << 5) | value as u32;
        bits += 5;
        if bits >= 8 {
            out.push(((acc >> (bits - 8)) & 0xff) as u8);
            bits -= 8;
        }
    }
    out
}

#[allow(dead_code)]
pub fn encrypt(text: &str, key: &str) -> String {
    b32(&rc4_xor(text.as_bytes(), &key_bytes(key)))
}

/// Mirrors TextDecoder in non-fatal mode: bad sequences become U+FFFD.
pub fn decrypt(code: &str, key: &str) -> String {
    String::from_utf8_lossy(&rc4_xor(&unb32(code), &key_bytes(key))).into_owned()
}

pub fn printable(text: &str) -> bool {
    if text.contains('\u{FFFD}') {
        return false;
    }
    text.chars().all(|c| {
        let u = c as u32;
        (0x20..=0x7E).contains(&u)
            || (0x3000..=0x9FFF).contains(&u)
            || (0xFF00..=0xFFEF).contains(&u)
            || c == '|'
            || c == ':'
    })
}

#[derive(Debug, Clone, PartialEq)]
pub struct Field {
    pub key: String,
    pub label: String,
    pub value: String,
}

/// Returns None when the text is not recognisable as a label, matching the
/// page's rule: no parts, or every part fell back to the "?" key.
pub fn parse_fields(text: &str) -> Option<Vec<Field>> {
    let parts: Vec<&str> = text.split('|').filter(|p| !p.is_empty()).collect();
    if parts.is_empty() {
        return None;
    }
    let table = labels();
    let rows: Vec<Field> = parts
        .iter()
        .map(|part| match part.chars().position(|c| c == ':') {
            Some(index) if index > 0 && index <= 2 => {
                let key: String = part.chars().take(index).collect::<String>().to_uppercase();
                let value: String = part.chars().skip(index + 1).collect();
                let label = table
                    .get(key.as_str())
                    .map(|s| s.to_string())
                    .unwrap_or_else(|| format!("字段 {key}"));
                Field { key, label, value }
            }
            _ => Field {
                key: "?".to_string(),
                label: "内容".to_string(),
                value: part.to_string(),
            },
        })
        .collect();
    if rows.iter().all(|r| r.key == "?") {
        return None;
    }
    Some(rows)
}

/// Decides what to actually type, and returns the parsed fields for display.
/// Never fails: anything unrecognised falls back to the raw code.
pub fn resolve(code: &str, mode: &str, key: &str, field: &str) -> (String, Option<Vec<Field>>) {
    let outcome = decode_label(code, key);
    let fields = match &outcome {
        Outcome::Plain(rows) => Some(rows.clone()),
        Outcome::Decrypted(rows) => Some(rows.clone()),
        _ => None,
    };
    if mode == "raw" {
        return (code.to_string(), fields);
    }
    let text = match &outcome {
        Outcome::Plain(_) => code.trim().to_string(),
        Outcome::Decrypted(_) => decrypt(code, key),
        _ => return (code.to_string(), fields),
    };
    if mode == "plain" {
        return (text, fields);
    }
    if let Outcome::Plain(_) | Outcome::Decrypted(_) = outcome {
        if let Some(rows) = &fields {
            if let Some(hit) = rows.iter().find(|r| r.key.eq_ignore_ascii_case(field)) {
                return (hit.value.clone(), fields);
            }
        }
    }
    (code.to_string(), fields)
}

#[derive(Debug, PartialEq)]
pub enum Outcome {
    Empty,
    Plain(Vec<Field>),
    BadFormat,
    WrongKey,
    Decrypted(Vec<Field>),
}

/// Same decision order as tryDecode() on the page.
pub fn decode_label(code: &str, key: &str) -> Outcome {
    let code = code.trim();
    if code.is_empty() {
        return Outcome::Empty;
    }
    if let Some(rows) = parse_fields(code) {
        return Outcome::Plain(rows);
    }
    if !code
        .chars()
        .all(|c| c.is_ascii_alphabetic() || matches!(c, '2'..='7' | ' ' | '\t' | '\n' | '\r'))
    {
        return Outcome::BadFormat;
    }
    let text = decrypt(code, key);
    match parse_fields(&text) {
        Some(rows) if printable(&text) => Outcome::Decrypted(rows),
        _ => Outcome::WrongKey,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;

    const FIXTURE: &str = include_str!("../../../shared/vectors.json");

    fn fixture() -> Value {
        serde_json::from_str(FIXTURE).expect("vectors.json must parse")
    }

    fn hex(bytes: &[u8]) -> String {
        bytes.iter().map(|b| format!("{b:02x}")).collect()
    }

    #[test]
    fn encrypt_matches_js() {
        let mut checked = 0usize;
        for case in fixture()["vectors"].as_array().unwrap() {
            let text = case["text"].as_str().unwrap();
            let key = case["key"].as_str().unwrap();
            let want = case["cipher"].as_str().unwrap();
            assert_eq!(encrypt(text, key), want, "encrypt mismatch for {text:?} / {key:?}");
            checked += 1;
        }
        assert!(checked > 50, "expected many vectors, got {checked}");
    }

    #[test]
    fn decrypt_matches_js_including_replacement_chars() {
        let mut checked = 0usize;
        for case in fixture()["vectors"].as_array().unwrap() {
            let cipher = case["cipher"].as_str().unwrap();
            let key = case["key"].as_str().unwrap();
            assert_eq!(decrypt(cipher, key), case["text"].as_str().unwrap());
            // The hard part: TextDecoder's U+FFFD placement must match byte for byte.
            assert_eq!(
                decrypt(cipher, "definitely-wrong"),
                case["wrong_key"].as_str().unwrap(),
                "wrong-key output differs for {cipher:?}"
            );
            checked += 1;
        }
        assert!(checked > 50);
    }

    #[test]
    fn base32_matches_js() {
        for case in fixture()["b32"].as_array().unwrap() {
            let n = case["n"].as_u64().unwrap() as usize;
            let bytes: Vec<u8> = (0..n)
                .map(|i| ((i * 37 + 11) & 0xff) as u8)
                .collect();
            assert_eq!(b32(&bytes), case["enc"].as_str().unwrap(), "b32 n={n}");
            assert_eq!(hex(&unb32(case["enc"].as_str().unwrap())), case["back"].as_str().unwrap());
        }
    }

    #[test]
    fn unb32_ignores_non_alphabet() {
        for case in fixture()["strip"].as_array().unwrap() {
            assert_eq!(
                hex(&unb32(case["input"].as_str().unwrap())),
                case["output"].as_str().unwrap(),
                "strip mismatch"
            );
        }
    }

    #[test]
    fn field_parsing_rules() {
        let rows = parse_fields("S:1|P:2").unwrap();
        assert_eq!((rows[0].label.as_str(), rows[1].label.as_str()), ("序列号", "价格"));
        assert_eq!(parse_fields("no colon here"), None, "all-? rows must not count");
        assert_eq!(parse_fields("ABC:1"), None, "key longer than 2 chars falls back");
        assert_eq!(parse_fields(""), None);
        assert_eq!(parse_fields("S:1||P:2").unwrap().len(), 2, "empty parts dropped");
        let nested = parse_fields("S:a:b").unwrap();
        assert_eq!(nested[0].value, "a:b", "only the first colon splits");
    }

    #[test]
    fn printable_rejects_control_and_replacement() {
        assert!(printable("S:序列号|N:ok"));
        assert!(!printable("N:tab\there"));
        assert!(!printable("x\u{FFFD}y"));
    }

    #[test]
    fn outcome_order_matches_page() {
        assert_eq!(decode_label("", "k"), Outcome::Empty);
        assert_eq!(decode_label("S:SN1", "k"), Outcome::Plain(parse_fields("S:SN1").unwrap()));
        assert_eq!(decode_label("zzz!", "k"), Outcome::BadFormat);
        let cipher = encrypt("S:SN1|P:9", DEFAULT_KEY);
        match decode_label(&cipher, DEFAULT_KEY) {
            Outcome::Decrypted(rows) => assert_eq!(rows[1].value, "9"),
            other => panic!("expected Decrypted, got {other:?}"),
        }
        assert_eq!(decode_label(&cipher, "wrong-key"), Outcome::WrongKey);
    }
}
