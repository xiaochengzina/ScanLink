use std::collections::HashMap;

use std::net::UdpSocket;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use serde_json::{json, Value};
use tiny_http::{Header, Response, Server};

use crate::proto::{token, unb64, verify, SVC, V};
use crate::store::{self, Config, Device};

const NONCE_TTL: Duration = Duration::from_secs(60);
const SESSION_TTL: Duration = Duration::from_secs(12 * 3600);
const PRESENCE_TTL: Duration = Duration::from_secs(20);
pub const MAX_CODE: usize = 4096;
const MAX_MID: usize = 64;
const MID_TTL: Duration = Duration::from_secs(120);
const MID_WINDOW: usize = 128;
pub const MAX_BODY: u64 = 65_536;

type Callback = dyn Fn(&str, &str, &str) + Send + Sync;
// Arc, not Box: the callback is cloned out and invoked after releasing the lock,
// so a callback that touches the engine again cannot deadlock on its own slot.

#[derive(Clone)]
pub struct Last {
    pub code: String,
    pub src: String,
    pub device: String,
}

pub struct Engine {
    pub cfg: Mutex<Config>,
    nonces: Mutex<HashMap<String, Instant>>,
    sessions: Mutex<HashMap<String, (String, Instant)>>,
    presence: Mutex<HashMap<String, Instant>>,
    recent: Mutex<Vec<(String, Instant, Value)>>,
    pub last: Mutex<Option<Last>>,
    pub delivery: Mutex<Option<Value>>,
    pub scans: AtomicUsize,
    pub on_scan: Mutex<Option<Arc<Callback>>>,
}

impl Engine {
    pub fn new(cfg: Config) -> Arc<Engine> {
        Arc::new(Engine {
            cfg: Mutex::new(cfg),
            nonces: Mutex::new(HashMap::new()),
            sessions: Mutex::new(HashMap::new()),
            presence: Mutex::new(HashMap::new()),
            recent: Mutex::new(Vec::new()),
            last: Mutex::new(None),
            delivery: Mutex::new(None),
            scans: AtomicUsize::new(0),
            on_scan: Mutex::new(None),
        })
    }

    /// Runs the scan callback, then returns the delivery summary it recorded. The
    /// callback must not be invoked while holding its own lock and must not be nested
    /// with the route_scan locks it takes.
    fn on_scan_summary(&self, code: &str, src: &str, device_id: &str) -> Value {
        let callback = self.on_scan.lock().unwrap().clone();
        if let Some(cb) = callback {
            cb(code, src, device_id);
        }
        self.delivery.lock().unwrap().clone().unwrap_or(Value::Null)
    }

    fn prune(&self, now: Instant) {
        self.nonces.lock().unwrap().retain(|_, t| now.duration_since(*t) < NONCE_TTL);
        self.sessions.lock().unwrap().retain(|_, (_, t)| now.duration_since(*t) < SESSION_TTL);
        // Without this, every phone reinstall (each gets a fresh device id) leaves a
        // presence row that online() has to rescan forever.
        self.presence.lock().unwrap().retain(|_, t| now.duration_since(*t) < PRESENCE_TTL * 30);
    }

    pub fn issue_nonce(&self) -> String {
        let now = Instant::now();
        let value = token(16);
        let mut nonces = self.nonces.lock().unwrap();
        nonces.retain(|_, t| now.duration_since(*t) < NONCE_TTL);
        nonces.insert(value.clone(), now);
        value
    }

    /// `fresh` means the phone holds no device token and is authenticating with the
    /// pairing secret. That happens on a first pairing and also after the phone unbound
    /// itself while the PC was offline - in both cases the old row must be replaced,
    /// never rejected against a token the phone no longer has.
    pub fn authenticate(
        &self,
        device_id: &str,
        name: &str,
        nonce: &str,
        proof: &str,
        fresh: bool,
    ) -> Option<Value> {
        if device_id.is_empty() || nonce.is_empty() {
            return None;
        }
        let now = Instant::now();
        self.prune(now);
        if self.nonces.lock().unwrap().remove(nonce).is_none() {
            return None;
        }
        let mut cfg = self.cfg.lock().unwrap();
        let mut pending_save: Option<Config> = None;
        let known = cfg.devices.get(device_id).cloned();
        let key = match (&known, fresh) {
            (Some(device), false) => unb64(&device.token),
            _ => unb64(&cfg.secret),
        };
        if !verify(&key, proof, &[nonce, device_id, name]) {
            return None;
        }
        let (dev_token, first_pair) = match known {
            Some(device) if !fresh => (device.token, false),
            _ => {
                let issued = token(32);
                cfg.devices.insert(
                    device_id.to_string(),
                    Device { name: name.to_string(), token: issued.clone() },
                );
                pending_save = Some(cfg.clone());
                (issued, true)
            }
        };
        drop(cfg);
        // A stalled disk must not freeze the UI thread, which also takes this lock.
        if let Some(snapshot) = pending_save {
            store::save(&snapshot);
        }
        let sid = token(16);
        self.sessions.lock().unwrap().insert(sid.clone(), (device_id.to_string(), now));
        self.presence.lock().unwrap().insert(device_id.to_string(), now);
        Some(json!({"sid": sid, "device_id": device_id, "token": dev_token, "paired": first_pair}))
    }

    fn touch(&self, sid: &str) -> Option<String> {
        let now = Instant::now();
        let mut sessions = self.sessions.lock().unwrap();
        let device_id = sessions.get(sid).map(|(d, _)| d.clone())?;
        sessions.insert(sid.to_string(), (device_id.clone(), now));
        self.presence.lock().unwrap().insert(device_id.clone(), now);
        Some(device_id)
    }

    pub fn scan(&self, sid: &str, code: &str, src: &str) -> Option<Value> {
        let device_id = self.touch(sid)?;
        let n = self.scans.fetch_add(1, Ordering::SeqCst) + 1;
        *self.last.lock().unwrap() = Some(Last {
            code: code.to_string(),
            src: src.to_string(),
            device: device_id.clone(),
        });
        let summary = self.on_scan_summary(code, src, &device_id);
        let mut out = json!({"ok": true, "n": n});
        if let Some(route) = summary.get("route").cloned() {
            out["route"] = route;
        }
        Some(out)
    }

    /// Delivery is at-least-once: when the PC is merely slow to answer, the phone's read times
    /// out, it reconnects and sends the same code again. Typing it twice into a WMS form is a
    /// worse failure than the response the phone missed, so a resend carrying the same `mid`
    /// gets the original answer back without injecting anything.
    pub fn scan_idempotent(&self, sid: &str, code: &str, src: &str, mid: &str) -> Option<Value> {
        let key: String = mid.chars().take(MAX_MID).collect();
        if !key.is_empty() {
            if let Some(cached) = self.replay(&key) {
                let mut out = cached;
                out["replayed"] = json!(true);
                return Some(out);
            }
        }
        let mut out = self.scan(sid, code, src)?;
        if !key.is_empty() {
            let mut recent = self.recent.lock().unwrap();
            if recent.len() >= MID_WINDOW {
                recent.remove(0);
            }
            recent.push((key, Instant::now(), out.clone()));
        }
        out["replayed"] = json!(false);
        Some(out)
    }

    fn replay(&self, mid: &str) -> Option<Value> {
        let now = Instant::now();
        let mut recent = self.recent.lock().unwrap();
        recent.retain(|(_, seen, _)| now.duration_since(*seen) < MID_TTL);
        recent.iter().find(|(key, _, _)| key == mid).map(|(_, _, reply)| reply.clone())
    }

    pub fn drop_session(&self, sid: &str) {
        self.sessions.lock().unwrap().remove(sid);
    }

    /// Removes a device and everything hanging off it. Reachable both from the phone
    /// (authenticated by its session) and from the PC UI (chosen by device id).
    pub fn forget_device_by_id(&self, device_id: &str) -> bool {
        let snapshot = {
            let mut cfg = self.cfg.lock().unwrap();
            if cfg.devices.remove(device_id).is_some() {
                Some(cfg.clone())
            } else {
                None
            }
        };
        let Some(snapshot) = snapshot else { return false };
        store::save(&snapshot);
        self.sessions.lock().unwrap().retain(|_, (id, _)| id != device_id);
        self.presence.lock().unwrap().remove(device_id);
        true
    }

    /// Phone-initiated unbinding: the caller proves ownership with a live session.
    pub fn forget_device(&self, sid: &str) -> Option<String> {
        let device_id = self.touch(sid)?;
        if self.forget_device_by_id(&device_id) {
            Some(device_id)
        } else {
            None
        }
    }

    pub fn online(&self) -> Vec<Value> {
        let now = Instant::now();
        let cfg = self.cfg.lock().unwrap();
        self.presence
            .lock()
            .unwrap()
            .iter()
            .filter(|(_, t)| now.duration_since(**t) < PRESENCE_TTL)
            .map(|(id, t)| {
                json!({
                    "device_id": id,
                    "name": cfg.devices.get(id).map(|d| d.name.clone()).unwrap_or_default(),
                    "age": now.duration_since(*t).as_secs_f64().round(),
                })
            })
            .collect()
    }

    pub fn info(&self) -> Value {
        let cfg = self.cfg.lock().unwrap();
        json!({
            "v": V,
            "svc": SVC,
            "name": cfg.pc_name,
            "paired": !cfg.devices.is_empty(),
            "devices": cfg.devices.len(),
            "typing_enabled": cfg.typing_enabled,
            "enter_suffix": cfg.enter_suffix,
            "focus_whitelist": cfg.focus_whitelist,
        })
    }
}

fn handle(eng: &Engine, method: &str, path: &str, sid: &str, body: &Value) -> (u16, Value) {
    match (method, path) {
        ("GET", "/info") => (200, eng.info()),
        ("GET", "/nonce") => (200, json!({"nonce": eng.issue_nonce()})),
        ("GET", "/hb") => match eng.touch(sid) {
            Some(device_id) => (200, json!({"ok": true, "device_id": device_id})),
            None => (401, json!({"ok": false, "error": "needs_auth"})),
        },
        ("POST", "/auth") => {
            let result = eng.authenticate(
                body.get("device_id").and_then(Value::as_str).unwrap_or(""),
                body.get("name").and_then(Value::as_str).unwrap_or(""),
                body.get("nonce").and_then(Value::as_str).unwrap_or(""),
                body.get("mac").and_then(Value::as_str).unwrap_or(""),
                body.get("fresh").and_then(Value::as_bool).unwrap_or(false),
            );
            match result {
                Some(value) => (200, json!({"ok": true, "sid": value["sid"], "device_id": value["device_id"],
                                            "token": value["token"], "paired": value["paired"]})),
                None => (403, json!({"ok": false, "error": "auth_failed"})),
            }
        }
        ("POST", "/scan") => {
            let code = body.get("code").and_then(Value::as_str).unwrap_or("");
            if code.is_empty() || code.chars().count() > MAX_CODE {
                return (400, json!({"ok": false, "error": "bad_code"}));
            }
            let src = body.get("src").and_then(Value::as_str).unwrap_or("camera");
            let mid = body.get("mid").and_then(Value::as_str).unwrap_or("");
            match eng.scan_idempotent(sid, code, src, mid) {
                Some(value) => (200, value),
                None => (401, json!({"ok": false, "error": "needs_auth"})),
            }
        }
        ("POST", "/bye") => {
            eng.drop_session(sid);
            (200, json!({"ok": true}))
        }
        ("POST", "/unpair") => match eng.forget_device(sid) {
            Some(device_id) => (200, json!({"ok": true, "device_id": device_id})),
            None => (401, json!({"ok": false, "error": "needs_auth"})),
        }
        _ => (404, json!({"ok": false, "error": "not_found"})),
    }
}

pub fn serve_http(eng: Arc<Engine>, port: u16, stop: Arc<AtomicBool>) -> std::io::Result<()> {
    let server = Server::http(("0.0.0.0", port))
        .map_err(|err| std::io::Error::other(err.to_string()))?;
    let ctype = Header::from_bytes(&b"Content-Type"[..], &b"application/json; charset=utf-8"[..])
        .expect("valid header");
    while !stop.load(Ordering::Relaxed) {
        let mut request = match server.recv_timeout(Duration::from_millis(300)) {
            Ok(Some(request)) => request,
            Ok(None) => continue,
            // A transient accept error must not end ingestion: the GUI build cannot show
            // stderr, so breaking here would leave a healthy-looking but deaf server.
            Err(_) => {
                if stop.load(Ordering::Relaxed) {
                    break;
                }
                thread::sleep(Duration::from_millis(100));
                continue;
            }
        };
        let method = request.method().as_str().to_string();
        let path = request.url().split('?').next().unwrap_or("/").to_string();
        let sid = request
            .headers()
            .iter()
            .find(|h| h.field.equiv("X-Sid"))
            .map(|h| h.value.to_string())
            .unwrap_or_default();
        // Bound the read: Content-Length is attacker-controlled, and leaving an unread
        // remainder on a kept-alive connection makes it parse as the next request line.
        let mut raw = Vec::new();
        let mut too_large = false;
        {
            let reader = request.as_reader();
            let mut chunk = [0u8; 8192];
            loop {
                match reader.read(&mut chunk) {
                    Ok(0) => break,
                    Ok(n) => {
                        raw.extend_from_slice(&chunk[..n]);
                        if raw.len() as u64 > MAX_BODY {
                            too_large = true;
                            break;
                        }
                    }
                    Err(_) => break,
                }
            }
        }
        if too_large {
            let _ = request.respond(
                Response::from_string(r#"{"ok":false,"error":"too_large"}"#)
                    .with_status_code(413)
                    .with_header(ctype.clone()),
            );
            continue;
        }
        let raw = String::from_utf8_lossy(&raw).into_owned();
        let body: Value = serde_json::from_str(&raw).unwrap_or(Value::Null);
        let (status, payload) = handle(&eng, &method, &path, &sid, &body);
        let _ = request
            .respond(Response::from_string(payload.to_string()).with_status_code(status).with_header(ctype.clone()));
    }
    Ok(())
}

pub fn serve_udp(payload: Value, port: u16, stop: Arc<AtomicBool>) -> std::io::Result<()> {
    let sock = UdpSocket::bind(("0.0.0.0", port))?;
    sock.set_read_timeout(Some(Duration::from_millis(300)))?;
    let raw = payload.to_string();
    let mut buf = [0u8; 2048];
    while !stop.load(Ordering::Relaxed) {
        let (len, addr) = match sock.recv_from(&mut buf) {
            Ok(ok) => ok,
            Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => continue,
            Err(ref e) if e.kind() == std::io::ErrorKind::TimedOut => continue,
            Err(_) => break,
        };
        let Ok(req) = serde_json::from_str::<Value>(&String::from_utf8_lossy(&buf[..len])) else {
            continue;
        };
        if req.get("svc").and_then(Value::as_str) == Some(SVC)
            && req.get("q").and_then(Value::as_str) == Some("discover")
        {
            let _ = sock.send_to(raw.as_bytes(), addr);
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::Device;
    use std::sync::OnceLock;

    /// Tests must never write the operator's real pairing file. Serialised because the
    /// redirect lives in the process environment.
    fn test_guard() -> &'static std::sync::Mutex<()> {
        static LOCK: OnceLock<std::sync::Mutex<()>> = OnceLock::new();
        LOCK.get_or_init(|| {
            let dir = std::env::temp_dir().join("scanlink-test-config");
            let _ = std::fs::remove_dir_all(&dir);
            // Safe here: runs once, before any test thread can read the path.
            unsafe { std::env::set_var("SCANLINK_CONFIG_DIR", &dir) };
            std::sync::Mutex::new(())
        })
    }

    fn seeded() -> Arc<Engine> {
        let mut cfg = store::defaults();
        cfg.devices.insert("dev-a".into(), Device { name: "A".into(), token: "t".into() });
        cfg.devices.insert("dev-b".into(), Device { name: "B".into(), token: "t".into() });
        Engine::new(cfg)
    }

    #[test]
    fn unpair_by_id_clears_row_session_and_presence() {
        let _guard = test_guard().lock().unwrap_or_else(|e| e.into_inner());
        let engine = seeded();
        engine.sessions.lock().unwrap().insert("s-a".into(), ("dev-a".into(), Instant::now()));
        engine.presence.lock().unwrap().insert("dev-a".into(), Instant::now());

        assert!(engine.forget_device_by_id("dev-a"));

        let cfg = engine.cfg.lock().unwrap();
        assert!(!cfg.devices.contains_key("dev-a"), "row must be gone");
        assert!(cfg.devices.contains_key("dev-b"), "other device must survive");
        drop(cfg);
        assert!(engine.sessions.lock().unwrap().values().all(|(id, _)| id != "dev-a"));
        assert!(!engine.presence.lock().unwrap().contains_key("dev-a"));
        assert!(!engine.forget_device_by_id("dev-a"), "second removal reports false");
    }

    #[test]
    fn phone_unpair_requires_a_live_session() {
        let _guard = test_guard().lock().unwrap_or_else(|e| e.into_inner());
        let engine = seeded();
        assert_eq!(engine.forget_device("bogus-sid"), None);
        engine.sessions.lock().unwrap().insert("s-b".into(), ("dev-b".into(), Instant::now()));
        assert_eq!(engine.forget_device("s-b").as_deref(), Some("dev-b"));
        assert!(!engine.cfg.lock().unwrap().devices.contains_key("dev-b"));
    }

    #[test]
    fn a_resend_with_the_same_mid_types_only_once() {
        let _guard = test_guard().lock().unwrap_or_else(|e| e.into_inner());
        let engine = seeded();
        engine.sessions.lock().unwrap().insert("s-a".into(), ("dev-a".into(), Instant::now()));

        let first = engine.scan_idempotent("s-a", "DUP-1", "camera", "mid-1").unwrap();
        assert_eq!(first["replayed"], json!(false));
        let typed = engine.scans.load(Ordering::SeqCst);

        let again = engine.scan_idempotent("s-a", "DUP-1", "camera", "mid-1").unwrap();
        assert_eq!(again["replayed"], json!(true));
        assert_eq!(again["n"], first["n"], "a replay reports the original count");
        assert_eq!(engine.scans.load(Ordering::SeqCst), typed, "a resend must not inject again");

        let other = engine.scan_idempotent("s-a", "DUP-2", "camera", "mid-2").unwrap();
        assert_eq!(other["replayed"], json!(false));
        assert_eq!(engine.scans.load(Ordering::SeqCst), typed + 1);

        // An older phone sends no mid: it keeps the previous at-least-once behaviour rather
        // than being silently deduplicated on content.
        let anonymous = engine.scan_idempotent("s-a", "DUP-3", "camera", "").unwrap();
        assert_eq!(anonymous["replayed"], json!(false));
        assert_eq!(engine.scans.load(Ordering::SeqCst), typed + 2);
    }
}
