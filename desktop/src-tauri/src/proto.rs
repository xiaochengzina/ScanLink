use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use hmac::{Hmac, Mac};
use sha2::Sha256;

pub const V: u32 = 1;
pub const SVC: &str = "scanlink";
pub const PORT: u16 = 49217;

pub fn b64(raw: &[u8]) -> String {
    URL_SAFE_NO_PAD.encode(raw)
}

pub fn unb64(text: &str) -> Vec<u8> {
    URL_SAFE_NO_PAD.decode(text).unwrap_or_default()
}

pub fn token(nbytes: usize) -> String {
    use rand::RngCore;
    let mut buf = vec![0u8; nbytes];
    rand::thread_rng().fill_bytes(&mut buf);
    b64(&buf)
}

pub fn mac(key: &[u8], parts: &[&str]) -> String {
    let mut h = Hmac::<Sha256>::new_from_slice(key).expect("hmac accepts any key length");
    for (i, part) in parts.iter().enumerate() {
        if i > 0 {
            h.update(&[0]);
        }
        h.update(part.as_bytes());
    }
    b64(&h.finalize().into_bytes())
}

pub fn verify(key: &[u8], expected: &str, parts: &[&str]) -> bool {
    if expected.is_empty() {
        return false;
    }
    let got = mac(key, parts);
    if got.len() != expected.len() {
        return false;
    }
    let mut diff = 0u8;
    for (a, b) in got.bytes().zip(expected.bytes()) {
        diff |= a ^ b;
    }
    diff == 0
}

fn urlencode(value: &str) -> String {
    let mut out = String::new();
    for byte in value.bytes() {
        match byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(byte as char)
            }
            other => out.push_str(&format!("%{other:02X}")),
        }
    }
    out
}

pub fn pair_qr(pc_name: &str, ip: &str, port: u16, secret: &str) -> String {
    format!("{SVC}://pair?v={V}&n={}&i={ip}&p={port}&s={secret}", urlencode(pc_name))
}
