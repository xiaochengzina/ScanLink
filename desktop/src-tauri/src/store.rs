use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::path::PathBuf;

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

pub fn load() -> Config {
    let path = config_path().join("config.json");
    if let Ok(raw) = std::fs::read_to_string(&path) {
        if let Ok(cfg) = serde_json::from_str::<Config>(&raw) {
            if crate::proto::unb64(&cfg.secret).len() == 32 {
                return cfg;
            }
        }
    }
    let cfg = defaults();
    save(&cfg);
    cfg
}

pub fn save(cfg: &Config) {
    let dir = config_path();
    let _ = std::fs::create_dir_all(&dir);
    if let Ok(raw) = serde_json::to_string_pretty(cfg) {
        let _ = std::fs::write(dir.join("config.json"), raw);
    }
}
