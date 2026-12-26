use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::path::{Path, PathBuf};

use crate::proto::{token, V};

#[derive(Serialize, Deserialize, Clone, Debug)]
pub struct Device {
    pub name: String,
    pub token: String,
}

#[derive(Serialize, Deserialize, Clone, Debug)]
pub struct Config {
    pub v: u32,
    pub pc_name: String,
    pub secret: String,
    pub devices: BTreeMap<String, Device>,
    pub typing_enabled: bool,
    pub enter_suffix: bool,
    #[serde(default)]
    pub focus_whitelist: Vec<String>,
    /// 字符解析的总开关。规则本身写死在 parse.rs,这里只存开关,老配置文件缺这一项也能读。
    #[serde(default)]
    pub parse_enabled: bool,
    /// 每条规则自己的小开关,按规则名存。缺省视为开;名字对不上的条目忽略。
    #[serde(default)]
    pub parse_rule_state: BTreeMap<String, bool>,
    /// 规则命中的输出是否强制大写。老配置缺这一项时按开处理,和 defaults() 一致。
    #[serde(default = "parse_uppercase_on")]
    pub parse_uppercase: bool,
}

fn parse_uppercase_on() -> bool {
    true
}

fn env_first(keys: &[&str], fallback: &str) -> PathBuf {
    for key in keys {
        if let Ok(value) = std::env::var(key) {
            if !value.is_empty() {
                return PathBuf::from(value);
            }
        }
    }
    PathBuf::from(fallback)
}

pub fn config_path() -> PathBuf {
    // Also lets a second instance keep its own pairing without touching the user's.
    if let Ok(dir) = std::env::var("SCANLINK_CONFIG_DIR") {
        if !dir.is_empty() {
            let path = PathBuf::from(dir);
            let _ = std::fs::create_dir_all(&path);
            return path;
        }
    }
    let root = env_first(&["APPDATA"], &std::env::temp_dir().display().to_string());
    root.join("scanlink")
}

pub fn defaults() -> Config {
    Config {
        v: V,
        pc_name: std::env::var("COMPUTERNAME").unwrap_or_else(|_| "PC".to_string()),
        secret: token(32),
        devices: BTreeMap::new(),
        typing_enabled: true,
        enter_suffix: false,
        focus_whitelist: Vec::new(),
        parse_enabled: false,
        parse_rule_state: BTreeMap::new(),
        parse_uppercase: true,
    }
}

const CONFIG_FILE: &str = "config.json";
static SAVE_SEQ: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);

pub fn load() -> Config {
    load_from(&config_path())
}

/// A config we cannot use is never replaced silently. It holds every pairing, and losing
/// it means every phone has to re-scan the QR - which is exactly what a kill or a power
/// loss used to do, because the old write truncated the file in place and a half-written
/// file parsed as "no config at all".
fn load_from(dir: &Path) -> Config {
    let path = dir.join(CONFIG_FILE);
    let raw = match read_with_retry(&path) {
        Ok(raw) => raw,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            let cfg = defaults();
            let _ = save_to(dir, &cfg);
            return cfg;
        }
        // Present but unreadable: quarantining it is still better than minting a secret over
        // the top of it, and quarantine itself refuses to overwrite anything it cannot move.
        Err(_) => return quarantine(dir),
    };
    match serde_json::from_str::<Config>(&raw) {
        Ok(cfg) if crate::proto::unb64(&cfg.secret).len() == 32 => cfg,
        _ => quarantine(dir),
    }
}

/// On Windows a passing antivirus scan, an indexer or a backup can hold the file long enough to
/// fail an ordinary read. That is not a corrupt config, and treating it as one would rotate the
/// pairing secret and force every phone to re-scan the QR.
fn read_with_retry(path: &Path) -> std::io::Result<String> {
    let mut last = std::io::Error::new(std::io::ErrorKind::Other, "unreadable");
    for attempt in 0..4 {
        match std::fs::read_to_string(path) {
            Ok(raw) => return Ok(raw),
            Err(error) => {
                if error.kind() == std::io::ErrorKind::NotFound {
                    return Err(error);
                }
                last = error;
                std::thread::sleep(std::time::Duration::from_millis(75 * (attempt + 1)));
            }
        }
    }
    Err(last)
}

fn quarantine(dir: &Path) -> Config {
    let stamp = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|span| span.as_secs())
        .unwrap_or(0);
    let kept = dir.join(format!("{CONFIG_FILE}.corrupt-{stamp}"));
    if std::fs::rename(dir.join(CONFIG_FILE), &kept).is_err() {
        // Could not even move it aside, so do not write anything over it. The app runs on
        // an in-memory secret until the operator clears whatever is holding the file.
        return defaults();
    }
    let cfg = defaults();
    let _ = save_to(dir, &cfg);
    cfg
}

pub fn save(cfg: &Config) {
    if let Err(error) = save_to(&config_path(), cfg) {
        eprintln!("scanlink: config not saved: {error}");
    }
}

/// Write-then-rename, so the visible file is always either the old content or the new
/// content, never a prefix of it.
fn save_to(dir: &Path, cfg: &Config) -> std::io::Result<()> {
    use std::io::Write;
    std::fs::create_dir_all(dir)?;
    let raw = serde_json::to_string_pretty(cfg)?;
    // Unique per call: saves come from the HTTP handler threads and from the IPC commands, and
    // two writers sharing one temp path would truncate each other and could rename a
    // half-written file into place - the exact failure this function exists to prevent.
    let seq = SAVE_SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let tmp = dir.join(format!("{CONFIG_FILE}.tmp-{}-{seq}", std::process::id()));
    let result = (|| -> std::io::Result<()> {
        let mut file = std::fs::File::create(&tmp)?;
        file.write_all(raw.as_bytes())?;
        // Without this, a power loss can leave the renamed entry with no bytes behind it.
        file.sync_all()?;
        drop(file);
        std::fs::rename(&tmp, dir.join(CONFIG_FILE))
    })();
    if result.is_err() {
        let _ = std::fs::remove_file(&tmp);
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    fn dir(tag: &str) -> PathBuf {
        let path = std::env::temp_dir().join(format!("scanlink-store-{}-{tag}", std::process::id()));
        let _ = std::fs::remove_dir_all(&path);
        std::fs::create_dir_all(&path).unwrap();
        path
    }

    #[test]
    fn round_trip_keeps_secret_and_devices() {
        let base = dir("roundtrip");
        let mut cfg = defaults();
        cfg.secret = crate::proto::b64(&[7u8; 32]);
        cfg.devices.insert("dev-a".into(), Device { name: "A".into(), token: "tok-a".into() });
        save_to(&base, &cfg).unwrap();
        let back = load_from(&base);
        assert_eq!(back.secret, cfg.secret);
        assert_eq!(back.devices.len(), 1);
        assert_eq!(back.devices["dev-a"].name, "A");
        assert!(!base.join("config.json.tmp").exists(), "temp file must not linger");
    }

    #[test]
    fn first_run_writes_a_file_it_will_reuse() {
        let base = dir("firstrun");
        let first = load_from(&base);
        assert!(base.join("config.json").exists());
        assert_eq!(load_from(&base).secret, first.secret, "second run must not rotate the secret");
    }

    #[test]
    fn truncated_config_is_moved_aside_not_overwritten() {
        let base = dir("truncated");
        let original = "{\"v\":1,\"pc_name\":\"PC\",\"secret\":\"";
        std::fs::write(base.join("config.json"), original).unwrap();
        let fresh = load_from(&base);
        assert_eq!(crate::proto::unb64(&fresh.secret).len(), 32);
        let kept = std::fs::read_dir(&base)
            .unwrap()
            .filter_map(|e| e.ok())
            .filter(|e| e.file_name().to_string_lossy().starts_with("config.json.corrupt-"))
            .collect::<Vec<_>>();
        assert_eq!(kept.len(), 1, "the unreadable file must be preserved once");
        assert_eq!(std::fs::read_to_string(kept[0].path()).unwrap(), original);
    }

    #[test]
    fn well_formed_but_short_secret_is_also_quarantined() {
        let base = dir("shortsecret");
        let mut cfg = defaults();
        cfg.secret = crate::proto::b64(&[1u8; 8]);
        cfg.devices.insert("dev-a".into(), Device { name: "A".into(), token: "t".into() });
        std::fs::write(base.join("config.json"), serde_json::to_string(&cfg).unwrap()).unwrap();
        let fresh = load_from(&base);
        assert_ne!(fresh.secret, cfg.secret, "an unusable secret must not be kept");
        assert!(fresh.devices.is_empty());
        assert!(std::fs::read_dir(&base).unwrap().flatten().any(|e| e
            .file_name()
            .to_string_lossy()
            .starts_with("config.json.corrupt-")));
    }

    #[test]
    fn concurrent_saves_never_publish_a_torn_file() {
        // The bug this guards: a shared temp name lets two writer threads truncate each other and
        // rename a half-written file into place.
        let base = dir("concurrent");
        let threads: Vec<_> = (0..12u8)
            .map(|n| {
                let path = base.clone();
                std::thread::spawn(move || {
                    for round in 0..25 {
                        let mut cfg = defaults();
                        cfg.secret = crate::proto::b64(&[n; 32]);
                        cfg.pc_name = format!("pc-{n}-{round}");
                        save_to(&path, &cfg).unwrap();
                    }
                })
            })
            .collect();
        for thread in threads {
            thread.join().unwrap();
        }
        let raw = std::fs::read_to_string(base.join("config.json")).unwrap();
        let parsed: Config = serde_json::from_str(&raw).expect("file is always whole");
        assert_eq!(crate::proto::unb64(&parsed.secret).len(), 32);
        assert!(parsed.pc_name.starts_with("pc-"));
        let leftovers: Vec<_> = std::fs::read_dir(&base)
            .unwrap()
            .flatten()
            .filter(|e| e.file_name().to_string_lossy().contains(".tmp"))
            .collect();
        assert!(leftovers.is_empty(), "temp files left behind: {leftovers:?}");
    }

    #[test]
    fn an_interrupted_write_cannot_touch_the_live_file() {
        let base = dir("interrupted");
        let mut cfg = defaults();
        cfg.secret = crate::proto::b64(&[3u8; 32]);
        cfg.devices.insert("dev-a".into(), Device { name: "A".into(), token: "t".into() });
        save_to(&base, &cfg).unwrap();
        // A kill between creating the temp file and renaming it leaves only the temp file
        // half-written, which is the whole point of not writing in place.
        std::fs::write(base.join("config.json.tmp-12345-99"), "{\"v\":1,\"secr").unwrap();
        let back = load_from(&base);
        assert_eq!(back.secret, cfg.secret, "the live config must be untouched");
        assert_eq!(back.devices.len(), 1);
        let quarantined = std::fs::read_dir(&base)
            .unwrap()
            .flatten()
            .filter(|e| e.file_name().to_string_lossy().starts_with("config.json.corrupt-"))
            .count();
        assert_eq!(quarantined, 0, "a healthy config must not be quarantined");
    }

    #[test]
    fn a_config_written_before_the_parse_switch_still_loads() {
        // Every PC in the field has a config.json without this field. It must not be
        // quarantined, and the switch must come back off rather than on.
        let base = dir("preparse");
        let secret = crate::proto::b64(&[9u8; 32]);
        let legacy = format!(
            r#"{{"v":1,"pc_name":"PC","secret":"{secret}","devices":{{}},"typing_enabled":true,"enter_suffix":false,"focus_whitelist":[]}}"#
        );
        std::fs::write(base.join("config.json"), legacy).unwrap();
        let mut back = load_from(&base);
        assert_eq!(back.pc_name, "PC", "a legacy config must not be thrown away");
        assert!(!back.parse_enabled, "the switch defaults to off");

        back.parse_enabled = true;
        save_to(&base, &back).unwrap();
        assert!(load_from(&base).parse_enabled, "the switch must survive a save");
    }

    #[test]
    fn repeated_saves_never_leave_a_partial_file() {
        let base = dir("partial");
        for round in 0..20 {
            let mut cfg = defaults();
            cfg.secret = crate::proto::b64(&[round as u8; 32]);
            cfg.pc_name = format!("pc-{round}");
            save_to(&base, &cfg).unwrap();
            let raw = std::fs::read_to_string(base.join("config.json")).unwrap();
            let parsed: Config = serde_json::from_str(&raw).expect("file is always whole");
            assert_eq!(parsed.pc_name, format!("pc-{round}"));
        }
    }
}
