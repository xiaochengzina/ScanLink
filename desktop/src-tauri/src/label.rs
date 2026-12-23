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

/// Keys the WMS generator emits. Used to tell a real plaintext label apart from
/// an ordinary code that merely happens to contain "|" and a colon.
pub fn known_keys() -> Vec<&'static str> {
    vec!["S", "P", "D", "M", "C", "G", "F", "R", "N"]
}

/// A payload only counts as a label when it carries a serial plus at least one other
/// known WMS key. Applied to the decrypted path as well: exhaustive probing showed 32
/// short base32 inputs (AWRA..AWRN) decode to a bare "S:", which the key-alone argument
/// did not anticipate.
pub fn looks_like_wms(rows: &[Field]) -> bool {
    let known = known_keys();
    rows.iter().any(|r| r.key == "S")
        && rows.iter().filter(|r| known.contains(&r.key.as_str())).count() >= 2
}

/// The phone is the primary decoder and normally sends the serial number itself.
/// This is the fallback: if a raw label (plaintext or ciphertext) reaches the PC,
/// turn it into the serial number. Anything that is not a label passes through.
pub fn serial_of(code: &str) -> (String, Option<Vec<Field>>) {
    let fields = match decode_label(code, DEFAULT_KEY) {
        Outcome::Plain(rows) | Outcome::Decrypted(rows) if looks_like_wms(&rows) => rows,
        _ => return (code.to_string(), None),
    };
    // Short ciphertexts can decode to a bare "S:" by chance, which would type nothing
    // at all; an empty serial must fall back to the original code.
    let serial = fields
        .iter()
        .find(|f| f.key == "S")
        .map(|f| f.value.clone())
        .filter(|value| !value.is_empty())
        .unwrap_or_else(|| code.to_string());
    (serial, Some(fields))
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
    fn serial_fallback_behaviour() {
        let cipher = encrypt("S:SN42|P:9|M:x", DEFAULT_KEY);
        let (text, fields) = serial_of(&cipher);
        assert_eq!(text, "SN42", "ciphertext must become the serial");
        assert_eq!(fields.unwrap().len(), 3);

        let (text, _) = serial_of("S:SN7|P:8");
        assert_eq!(text, "SN7", "plaintext label must become the serial");

        let (text, fields) = serial_of("HELLO123");
        assert_eq!(text, "HELLO123", "non-label must pass through");
        assert!(fields.is_none());

        // A label with no S key must not swallow the code.
        let (text, _) = serial_of("P:8|M:x");
        assert_eq!(text, "P:8|M:x");
    }

    #[test]
    fn ordinary_codes_pass_through() {
        // Real-world shapes that must never be reinterpreted.
        let ordinary = [
            "6941487207563",                       // EAN-13
            "123456789012",                        // UPC-A
            "ABC-1234",                            // Code128 asset tag
            "https://xcz.me/p?id=7&t=2",           // URL with colons
            "MAT:77|LOT:9|SN:12345",               // pipes, but no WMS keys
            "SN:12345",                            // has a serial-ish key, only one
            "234567",                              // pure base32 alphabet, not a label
            "N:B2C3D4E5",                          // looks key-ish, single unknown-ish key
            "ME7Q====",                            // base32 padding chars
            "A1:B2|C3:D4",                         // two-letter keys outside the WMS set
        ];
        for code in ordinary {
            let (text, fields) = serial_of(code);
            assert_eq!(text, code, "must pass through untouched: {code}");
            assert!(fields.is_none(), "must not claim fields for: {code}");
        }
    }

    /// The phone sends the serial number itself, and the PC then runs this same
    /// fallback on it. Exhaustively prove no short base32-shaped string can be
    /// rewritten: the real label plaintext is 16 chars, so anything decoding from
    /// <=12 base32 chars (7 bytes) cannot possibly contain an "S:" field.
    #[test]
    fn serials_are_never_rewritten() {
        let mut checked = 0usize;
        for len in 1..=4usize {
            for raw in 0u32..(32u32.pow(len as u32)) {
                let mut value = raw;
                let mut code = String::new();
                for _ in 0..len {
                    code.insert(0, ALPHA[(value & 31) as usize] as char);
                    value >>= 5;
                }
                let (text, _) = serial_of(&code);
                assert_eq!(text, code, "serial-like input was rewritten: {code}");
                checked += 1;
            }
        }
        assert!(checked > 1_000_000, "expected exhaustive coverage, got {checked}");

        // Real serial shapes from the field must survive too.
        for serial in ["30379", "7000", "SN20261223", "A2B3C4", "30379|P:7000"] {
            let (text, _) = serial_of(serial);
            assert_eq!(text, serial, "real serial rewritten: {serial}");
        }
    }

    #[test]
    fn two_field_label_roundtrips() {
        // The actual WMS label shape: only S and P.
        let cipher = encrypt("S:30379|P:7000", DEFAULT_KEY);
        let (text, fields) = serial_of(&cipher);
        assert_eq!(text, "30379");
        assert_eq!(fields.unwrap().len(), 2);
    }

    #[test]
    fn plaintext_label_still_recognised() {
        let (text, fields) = serial_of("S:SN9|P:100|M:x");
        assert_eq!(text, "SN9");
        assert_eq!(fields.unwrap().len(), 3);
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
