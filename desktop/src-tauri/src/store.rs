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
    /// What to type when the scanned code is a WMS label: raw | plain | field.
    #[serde(default = "default_label_mode")]
    pub label_mode: String,
    #[serde(default = "default_label_key")]
    pub label_key: String,
    #[serde(default = "default_label_field")]
    pub label_field: String,
}

fn default_label_mode() -> String { "raw".to_string() }
fn default_label_key() -> String { crate::label::DEFAULT_KEY.to_string() }
fn default_label_field() -> String { "S".to_string() }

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
        label_mode: default_label_mode(),
        label_key: default_label_key(),
        label_field: default_label_field(),
    }
}

pub fn load() -> Config {
    let path = config_path().join("config.json");
    if let Ok(raw) = std::fs::read_to_string(&path) {
        if let Ok(cfg) = serde_json::from_str::<Config>(&raw) {
            if !cfg.secret.is_empty() {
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
