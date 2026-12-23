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
    }
}

const CONFIG_FILE: &str = "config.json";

pub fn load() -> Config {
    load_from(&config_path())
}

/// A config we cannot use is never replaced silently. It holds every pairing, and losing
/// it means every phone has to re-scan the QR - which is exactly what a kill or a power
/// loss used to do, because the old write truncated the file in place and a half-written
/// file parsed as "no config at all".
fn load_from(dir: &Path) -> Config {
    let path = dir.join(CONFIG_FILE);
    let raw = match std::fs::read_to_string(&path) {
        Ok(raw) => raw,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            let cfg = defaults();
            let _ = save_to(dir, &cfg);
            return cfg;
        }
        // Present but unreadable (locked by an editor or a scanner): quarantining it is
        // still better than minting a secret over the top of it.
        Err(_) => return quarantine(dir),
    };
    match serde_json::from_str::<Config>(&raw) {
        Ok(cfg) if crate::proto::unb64(&cfg.secret).len() == 32 => cfg,
        _ => return quarantine(dir),
    }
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
    let tmp = dir.join(format!("{CONFIG_FILE}.tmp"));
    let mut file = std::fs::File::create(&tmp)?;
    file.write_all(raw.as_bytes())?;
    // Without this, a power loss can leave the renamed entry with no bytes behind it.
    file.sync_all()?;
    drop(file);
    std::fs::rename(&tmp, dir.join(CONFIG_FILE))?;
    Ok(())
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
    fn an_interrupted_write_cannot_touch_the_live_file() {
        let base = dir("interrupted");
        let mut cfg = defaults();
        cfg.secret = crate::proto::b64(&[3u8; 32]);
        cfg.devices.insert("dev-a".into(), Device { name: "A".into(), token: "t".into() });
        save_to(&base, &cfg).unwrap();
        // A kill between creating the temp file and renaming it leaves only the temp
        // file half-written, which is the whole point of not writing in place.
        std::fs::write(base.join("config.json.tmp"), "{\"v\":1,\"secr").unwrap();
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
