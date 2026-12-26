#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod engine;
mod gate;
mod keytype;
mod label;
mod parse;
mod proto;
mod store;

use std::borrow::Cow;
use std::collections::{BTreeMap, BTreeSet};
use std::net::UdpSocket;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use serde_json::{json, Value};
use tauri::menu::{CheckMenuItem, Menu, MenuItem, PredefinedMenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Emitter, Manager, RunEvent, State, WebviewWindowBuilder};
use tauri_plugin_autostart::{MacosLauncher, ManagerExt};

const WINDOW: &str = "main";

struct Runtime {
    cfg: Arc<engine::Engine>,
    stop: Arc<AtomicBool>,
    ip: String,
    port: u16,
    tray_autostart: std::sync::Mutex<Option<CheckMenuItem<tauri::Wry>>>,
}

fn lan_ip() -> String {
    let sock = match UdpSocket::bind("0.0.0.0:0") {
        Ok(sock) => sock,
        Err(_) => return "127.0.0.1".to_string(),
    };
    if sock.connect(("8.8.8.8", 80)).is_ok() {
        if let Ok(addr) = sock.local_addr() {
            return addr.ip().to_string();
        }
    }
    "127.0.0.1".to_string()
}

fn qr_svg(text: &str) -> String {
    let code = match qrcode::QrCode::new(text.as_bytes()) {
        Ok(code) => code,
        Err(_) => return String::new(),
    };
    let width = code.width();
    let modules = code.to_colors();
    let border = 2usize;
    let side = width + border * 2;
    let mut rects = String::new();
    for (y, row) in modules.chunks(width).enumerate() {
        for (x, dark) in row.iter().enumerate() {
            if matches!(dark, qrcode::Color::Dark) {
                rects.push_str(&format!(
                    r#"<rect x="{}" y="{}" width="1" height="1"/>"#,
                    x + border,
                    y + border
                ));
            }
        }
    }
    format!(
        "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 {side} {side}' shape-rendering='crispEdges'>\
         <rect width='{side}' height='{side}' fill='#FFFFFF'/><g fill='#E96235'>{rects}</g></svg>"
    )
}

fn start_services(runtime: &Arc<Runtime>) {
    let port = runtime.port;
    let udp_payload = {
        let cfg = runtime.cfg.cfg.lock().unwrap();
        json!({"svc": proto::SVC, "v": proto::V, "name": cfg.pc_name, "ip": runtime.ip, "port": port})
    };
    {
        let engine = runtime.cfg.clone();
        let stop = runtime.stop.clone();
        thread::spawn(move || {
            if let Err(err) = engine::serve_http(engine, port, stop) {
                eprintln!("http server stopped: {err}");
            }
        });
    }
    {
        let stop = runtime.stop.clone();
        thread::spawn(move || {
            if let Err(err) = engine::serve_udp(udp_payload, port, stop) {
                eprintln!("udp responder stopped: {err}");
            }
        });
    }
}

/// CR/LF would submit a form even when the operator left "补回车" off, and BS/ESC can
/// edit or cancel whatever the focused app is doing. Only printable content is injected.
fn printable_only(text: &str) -> String {
    text.chars().filter(|c| !c.is_control()).collect()
}

/// One code -> config -> label resolution -> parse rules -> focus gate -> typed or clipboard.
/// Shared by the windowed and headless entry points so they cannot drift apart.
fn route_scan(engine: &Arc<engine::Engine>, code: &str, src: &str, device: &str) -> Value {
    let (typing, enter, whitelist, parse_on, rule_state, uppercase) = {
        let cfg = engine.cfg.lock().unwrap();
        (
            cfg.typing_enabled,
            cfg.enter_suffix,
            cfg.focus_whitelist.clone(),
            cfg.parse_enabled,
            cfg.parse_rule_state.clone(),
            cfg.parse_uppercase,
        )
    };
    let (resolved, fields) = label::serial_of(code);
    let enabled = |name: &str| rule_state.get(name).copied().unwrap_or(true);
    // 解析排在标签解码之后:标签密文交给规则只会被打乱,先还原成序列号再解析。
    let (parsed, rule) = if parse_on {
        parse::apply(&resolved, &enabled)
    } else {
        (Cow::Borrowed(resolved.as_str()), None)
    };
    // 大写只作用于规则命中的输出;没命中的原样打出不受这个开关影响。
    let parsed = match (rule, uppercase) {
        (Some(_), true) => Cow::Owned(parsed.to_uppercase()),
        _ => parsed,
    };
    let text = printable_only(&parsed);
    let dropped = text.chars().count() != resolved.chars().count();
    let focused = gate::foreground_process();
    let mut units = 0usize;
    let mut copied = false;
    let routed = match (typing, gate::allowed(&whitelist, &focused)) {
        (false, _) => "disabled",
        (true, true) => {
            let (injected, attempted) = keytype::type_text(&text, enter);
            units = injected;
            if injected == 0 && attempted > 0 {
                // Nothing landed: the focused window is probably elevated. Do not claim
                // success; keep the code out of the clipboard too so it is not lost.
                "blocked"
            } else {
                "typed"
            }
        }
        (true, false) => {
            copied = gate::copy_to_clipboard(&text);
            "clipboard"
        }
    };
    if routed == "blocked" {
        copied = gate::copy_to_clipboard(&text);
    }
    let rows: Vec<Value> = fields
        .as_ref()
        .map(|rows| {
            rows.iter()
                .map(|f| json!({"key": f.key, "label": f.label, "value": f.value}))
                .collect()
        })
        .unwrap_or_default();
    let summary = json!({
        "route": routed, "focused": focused, "copied": copied, "whitelist": whitelist,
        "partial": routed == "typed" && units > 0 && attempted_of(&text, enter) != units,
        "typed_text": text, "fields": rows, "typed_units": units, "stripped_control": dropped,
        "parse_rule": rule,
        "raw": code, "src": src, "device": device,
    });
    *engine.delivery.lock().unwrap() = Some(summary.clone());
    summary
}

fn attempted_of(text: &str, enter: bool) -> usize {
    text.encode_utf16().count() + usize::from(enter)
}

fn install_scan_hook(runtime: &Arc<Runtime>, emitter: &AppHandle) {
    let cb_engine = runtime.cfg.clone();
    let app = emitter.clone();
    *runtime.cfg.on_scan.lock().unwrap() = Some(Arc::new(move |code: &str, src: &str, device: &str| {
        let summary = route_scan(&cb_engine, code, src, device);
        let _ = app.emit("scan", summary);
    }));
}

/// Rebuilds the window if it was destroyed, otherwise just focuses it.
fn show_main_window(app: &AppHandle) {
    if let Some(window) = app.get_webview_window(WINDOW) {
        let _ = window.unminimize();
        let _ = window.show();
        let _ = window.set_focus();
        return;
    }
    let built = WebviewWindowBuilder::new(app, WINDOW, tauri::WebviewUrl::App("index.html".into()))
        .title("ScanLink")
        .inner_size(720.0, 524.0)
        // Default equals the smallest size that fits without scrolling; the window
        // stays resizable so it can only be made larger. Since the page split, the
        // tallest page is 解析 with the rule table open: 519px measured on the live
        // window (header bar 52 + nav 52 + card 398 + bottom padding 17; the header
        // bar is clamp(52px, 7vh, 72px) so it pins to 52 at short viewports).
        // 首页 needs about 472 and 设置 about 258. Collapse the rule table to get
        // back to about 385.
        .min_inner_size(720.0, 524.0)
        .resizable(true)
        .center()
        .visible(true)
        .build();
    if let Ok(window) = built {
        attach_close_handler(app, &window);
        let _ = window.set_focus();
    }
}

/// Closing the window tears down the WebView2 processes but keeps the service alive.
fn attach_close_handler(_app: &AppHandle, window: &tauri::WebviewWindow) {
    // Destroy this exact window. Looking it up by name after the delay would tear down a
    // window the user reopened from the tray inside that window.
    let target = window.clone();
    window.on_window_event(move |event| {
        if let tauri::WindowEvent::CloseRequested { api, .. } = event {
            api.prevent_close();
            let doomed = target.clone();
            thread::spawn(move || {
                std::thread::sleep(Duration::from_millis(150));
                let _ = doomed.destroy();
            });
        }
    });
}

fn build_tray(app: &AppHandle, runtime: &Arc<Runtime>) -> tauri::Result<()> {
    let open = MenuItem::with_id(app, "open", "打开主界面", true, None::<&str>)?;
    let autostart = CheckMenuItem::with_id(app, "autostart", "开机自动启动", true, true, None::<&str>)?;
    let quit = MenuItem::with_id(app, "quit", "退出 ScanLink", true, None::<&str>)?;
    let menu = Menu::with_items(
        app,
        &[&open, &autostart, &PredefinedMenuItem::separator(app)?, &quit],
    )?;
    *runtime.tray_autostart.lock().unwrap() = Some(autostart.clone());
    let toggler = autostart.clone();

    let mut builder = TrayIconBuilder::with_id("scanlink-tray")
        .menu(&menu)
        .show_menu_on_left_click(false)
        .tooltip("ScanLink · 局域网扫码桥")
        .on_menu_event(move |app, event| match event.id.as_ref() {
            "open" => show_main_window(app),
            "autostart" => {
                let enabled = !app.autolaunch().is_enabled().unwrap_or(false);
                let ok = match enabled {
                    true => app.autolaunch().enable().is_ok(),
                    false => app.autolaunch().disable().is_ok(),
                };
                let _ = toggler.set_checked(ok && enabled);
            }
            "quit" => app.exit(0),
            _ => {}
        })
        .on_tray_icon_event(|tray, event| {
            if let TrayIconEvent::Click {
                button: MouseButton::Left,
                button_state: MouseButtonState::Up,
                ..
            } = event
            {
                show_main_window(tray.app_handle());
            }
        });

    if let Some(icon) = app.default_window_icon() {
        builder = builder.icon(icon.clone());
    }
    builder.build(app)?;
    let _ = autostart.set_checked(app.autolaunch().is_enabled().unwrap_or(false));
    Ok(())
}

#[tauri::command]
fn pair_payload(state: State<'_, Arc<Runtime>>) -> Value {
    let cfg = state.cfg.cfg.lock().unwrap();
    let payload = proto::pair_qr(&cfg.pc_name, &state.ip, state.port, &cfg.secret);
    json!({"payload": payload, "svg": qr_svg(&payload), "ip": state.ip,
           "port": state.port, "name": cfg.pc_name})
}

#[tauri::command]
fn status(app: AppHandle, state: State<'_, Arc<Runtime>>) -> Value {
    let mut info = state.cfg.info();
    info["ip"] = json!(state.ip);
    info["port"] = json!(state.port);
    info["device_list"] = json!(
        state.cfg.cfg.lock().unwrap().devices.iter()
            .map(|(id, d)| json!({"device_id": id, "name": d.name}))
            .collect::<Vec<Value>>()
    );
    info["online"] = json!(state.cfg.online());
    info["scans"] = json!(state.cfg.scans.load(Ordering::SeqCst));
    // 只给桌面界面,不进 /info:手机不需要知道解析规则,局域网契约保持原样。
    info["parse_enabled"] = json!(state.cfg.cfg.lock().unwrap().parse_enabled);
    info["parse_rule_state"] = json!(state.cfg.cfg.lock().unwrap().parse_rule_state);
    info["parse_uppercase"] = json!(state.cfg.cfg.lock().unwrap().parse_uppercase);
    info["parse_rules"] = json!(
        parse::listed()
            .into_iter()
            .map(|(name, pattern, replacement)| json!({"name": name, "pattern": pattern, "replacement": replacement}))
            .collect::<Vec<Value>>()
    );
    info["window_open"] = json!(app.get_webview_window(WINDOW).is_some());
    info["autostart"] = json!(app.autolaunch().is_enabled().unwrap_or(false));
    info["last"] = match state.cfg.last.lock().unwrap().as_ref() {
        Some(last) => json!({"code": last.code, "src": last.src, "device": last.device}),
        None => Value::Null,
    };
    info["delivery"] = match state.cfg.delivery.lock().unwrap().as_ref() {
        Some(value) => value.clone(),
        None => Value::Null,
    };
    info
}

#[tauri::command]
fn set_flags(state: State<'_, Arc<Runtime>>, typing: Option<bool>, enter: Option<bool>) -> Value {
    let mut cfg = state.cfg.cfg.lock().unwrap();
    if let Some(value) = typing {
        cfg.typing_enabled = value;
    }
    if let Some(value) = enter {
        cfg.enter_suffix = value;
    }
    store::save(&cfg);
    json!({"typing_enabled": cfg.typing_enabled, "enter_suffix": cfg.enter_suffix})
}

#[tauri::command]
fn set_whitelist(state: State<'_, Arc<Runtime>>, rules: Vec<String>) -> Value {
    let mut cfg = state.cfg.cfg.lock().unwrap();
    cfg.focus_whitelist = rules
        .iter()
        .map(|rule| rule.trim().to_lowercase())
        .filter(|rule| !rule.is_empty())
        .collect();
    store::save(&cfg);
    json!({"focus_whitelist": cfg.focus_whitelist})
}

#[derive(serde::Deserialize)]
struct RuleToggle {
    name: String,
    enabled: bool,
}

/// 主开关和每条规则的小开关一起存。规则名对不上的条目丢掉,免得规则改名后留下死配置。
#[tauri::command]
fn set_parse(
    state: State<'_, Arc<Runtime>>,
    enabled: bool,
    rules: Vec<RuleToggle>,
    uppercase: bool,
) -> Value {
    let known: BTreeSet<&str> = parse::listed().iter().map(|(name, _, _)| *name).collect();
    let mut cfg = state.cfg.cfg.lock().unwrap();
    cfg.parse_enabled = enabled;
    cfg.parse_rule_state = rules
        .into_iter()
        .filter(|rule| known.contains(rule.name.as_str()))
        .map(|rule| (rule.name, rule.enabled))
        .collect();
    cfg.parse_uppercase = uppercase;
    store::save(&cfg);
    json!({
        "parse_enabled": cfg.parse_enabled,
        "parse_rule_state": cfg.parse_rule_state,
        "parse_uppercase": cfg.parse_uppercase,
    })
}

fn preview_of(code: &str, rule_state: &BTreeMap<String, bool>, uppercase: bool) -> Value {
    let bounded: String = code.chars().take(engine::MAX_CODE).collect();
    let enabled = |name: &str| rule_state.get(name).copied().unwrap_or(true);
    let (resolved, _) = label::serial_of(&bounded);
    let (parsed, rule) = parse::apply(&resolved, &enabled);
    let parsed = match (rule, uppercase) {
        (Some(_), true) => Cow::Owned(parsed.to_uppercase()),
        _ => parsed,
    };
    let text = printable_only(&parsed);
    json!({
        "input": bounded,
        "output": text,
        "rule": rule,
        "changed": text != bounded,
    })
}

/// 「试一下」框:贴一段码,看它会变成什么。故意不看主开关 parse_enabled —— 规则是写死的,
/// 主开关关着的时候也该能验证规则本身;但每条规则自己的小开关照旧生效。不投递任何东西。
#[tauri::command]
fn parse_preview(state: State<'_, Arc<Runtime>>, code: String) -> Value {
    let (rule_state, uppercase) = {
        let cfg = state.cfg.cfg.lock().unwrap();
        (cfg.parse_rule_state.clone(), cfg.parse_uppercase)
    };
    preview_of(&code, &rule_state, uppercase)
}

#[tauri::command]
fn set_autostart(app: AppHandle, state: State<'_, Arc<Runtime>>, enabled: bool) -> Value {
    let result = match enabled {
        true => app.autolaunch().enable(),
        false => app.autolaunch().disable(),
    };
    if let Some(item) = state.tray_autostart.lock().unwrap().as_ref() {
        let _ = item.set_checked(enabled && result.is_ok());
    }
    json!({"ok": result.is_ok(), "autostart": app.autolaunch().is_enabled().unwrap_or(false)})
}

/// Unbinding from the PC side. The phone keeps its own token, so after this it can no
/// longer authenticate and is told to pair again (see MainActivity.rejectedByPc).
#[tauri::command]
fn unpair(state: State<'_, Arc<Runtime>>, device_id: String) -> Value {
    let removed = state.cfg.forget_device_by_id(&device_id);
    json!({"ok": removed, "device_id": device_id})
}

#[tauri::command]
fn hide_to_tray(app: AppHandle) -> Value {
    if let Some(window) = app.get_webview_window(WINDOW) {
        let _ = window.hide();
        let app = app.clone();
        thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(150));
            if let Some(win) = app.get_webview_window(WINDOW) {
                let _ = win.destroy();
            }
        });
    }
    json!({"ok": true})
}

fn run_headless() {
    use std::io::Write;
    let cfg = store::load();
    let ip = lan_ip();
    let port = proto::PORT;
    let engine = engine::Engine::new(cfg);
    let payload = {
        let cfg = engine.cfg.lock().unwrap();
        proto::pair_qr(&cfg.pc_name, &ip, port, &cfg.secret)
    };
    {
        let eng = engine.clone();
        *engine.on_scan.lock().unwrap() = Some(Arc::new(move |code: &str, src: &str, device: &str| {
            let summary = route_scan(&eng, code, src, device);
            println!("[scan] {code} -> {}", summary["route"]);
            let _ = std::io::stdout().flush();
        }));
    }
    let runtime = Arc::new(Runtime {
        cfg: engine,
        stop: Arc::new(AtomicBool::new(false)),
        ip,
        port,
        tray_autostart: std::sync::Mutex::new(None),
    });
    start_services(&runtime);
    let svg = qr_svg(&payload);
    if !svg.is_empty() {
        let _ = std::fs::write(store::config_path().join("pair-qr.svg"), svg);
    }
    println!("ScanLink headless on {}:{}", runtime.ip, runtime.port);
    println!("pairing payload: {payload}");
    println!("pairing QR svg:  {}", store::config_path().join("pair-qr.svg").display());
    println!("Ctrl+C to stop.");
    loop {
        thread::sleep(Duration::from_millis(500));
    }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.iter().any(|a| a == "--quiet") {
        run_headless();
        return;
    }
    let start_hidden = args.iter().any(|a| a == "--tray");

    tauri::Builder::default()
        .plugin(tauri_plugin_opener::init())
        .plugin(tauri_plugin_autostart::init(MacosLauncher::LaunchAgent, Some(vec!["--tray"])))
        .plugin(tauri_plugin_single_instance::init(|app, _argv, _cwd| {
            show_main_window(&app.clone());
        }))
        .setup(move |app| {
            let cfg = store::load();
            let runtime = Arc::new(Runtime {
                cfg: engine::Engine::new(cfg),
                stop: Arc::new(AtomicBool::new(false)),
                ip: lan_ip(),
                port: proto::PORT,
                tray_autostart: std::sync::Mutex::new(None),
            });
            install_scan_hook(&runtime, app.handle());
            start_services(&runtime);
            build_tray(app.handle(), &runtime)?;
            app.manage(runtime);
            if !start_hidden {
                show_main_window(&app.handle().clone());
            }
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            pair_payload, status, set_flags, set_whitelist, set_parse, parse_preview,
            set_autostart, unpair, hide_to_tray
        ])
        .build(tauri::generate_context!())
        .expect("error while building scanlink")
        .run(|_app, event| match event {
            // Losing the last window must not stop the service; only tray "quit" does.
            RunEvent::ExitRequested { code, api, .. } => {
                if code.is_none() {
                    api.prevent_exit();
                }
            }
            _ => {}
        });
}

#[cfg(test)]
mod tests {
    use super::{preview_of, printable_only};
    use crate::label;
    use std::collections::BTreeMap;

    fn from_codes(codes: &[u32]) -> String {
        codes.iter().filter_map(|c| char::from_u32(*c)).collect()
    }

    /// 解析排在标签解码之后:密文要先还原成序列号,规则才看得见内容。
    /// 顺序反过来,规则就会在密文上乱改一通。
    #[test]
    fn preview_decodes_a_label_before_rules_see_it() {
        let cipher = label::encrypt("S:SN42|P:9|M:x", label::DEFAULT_KEY);
        let out = preview_of(&cipher, &BTreeMap::new(), true);
        assert_eq!(out["output"].as_str().unwrap(), "SN42");
        assert!(out["rule"].is_null(), "no rule is baked in yet");
    }

    #[test]
    fn preview_leaves_ordinary_codes_alone() {
        let out = preview_of("https://xcz.me/p?id=7&t=2", &BTreeMap::new(), true);
        assert_eq!(out["output"].as_str().unwrap(), "https://xcz.me/p?id=7&t=2");
        assert_eq!(out["changed"], serde_json::json!(false));
        assert!(out["rule"].is_null());
    }

    /// 大写开关只作用于规则命中的输出;没命中的原样打出不受它影响。
    #[test]
    fn uppercase_switch_touches_only_rule_hits() {
        let on = preview_of("ab1234567x,cd12345#ab2", &BTreeMap::new(), true);
        assert_eq!(on["output"].as_str().unwrap(), "AB1234567X");
        let off = preview_of("ab1234567x,cd12345#ab2", &BTreeMap::new(), false);
        assert_eq!(off["output"].as_str().unwrap(), "ab1234567x");

        let passthrough = preview_of("abc,def", &BTreeMap::new(), true);
        assert_eq!(passthrough["output"].as_str().unwrap(), "abc,def");
        assert!(passthrough["rule"].is_null());
    }

    #[test]
    fn control_characters_are_not_injected() {
        // B E CR LF A  ->  CR and LF must never reach the focused window
        assert_eq!(printable_only(&from_codes(&[0x42, 0x45, 0x0D, 0x0A, 0x41])), "BEA");
        // a TAB b BEL c ESC d
        assert_eq!(printable_only(&from_codes(&[0x61, 0x09, 0x62, 0x07, 0x63, 0x1B, 0x64])), "abcd");
        assert_eq!(printable_only("正常中文 SN-1"), "正常中文 SN-1");
        assert_eq!(printable_only(""), "");
    }
}
