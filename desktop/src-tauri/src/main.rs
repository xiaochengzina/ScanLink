#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod engine;
mod gate;
mod keytype;
mod proto;
mod store;

use std::net::UdpSocket;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc};
use std::thread;
use std::time::Duration;

use serde_json::{json, Value};
use tauri::{Emitter, Manager, State};

struct Runtime {
    cfg: Arc<engine::Engine>,
    stop: Arc<AtomicBool>,
    ip: String,
    port: u16,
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

#[tauri::command]
fn pair_payload(state: State<'_, Arc<Runtime>>) -> Value {
    let cfg = state.cfg.cfg.lock().unwrap();
    let payload = proto::pair_qr(&cfg.pc_name, &state.ip, state.port, &cfg.secret);
    let qr = qr_svg(&payload);
    json!({"payload": payload, "svg": qr, "ip": state.ip, "port": state.port, "name": cfg.pc_name})
}

#[tauri::command]
fn status(state: State<'_, Arc<Runtime>>) -> Value {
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
fn unpair(state: State<'_, Arc<Runtime>>, device_id: String) -> Value {
    let mut cfg = state.cfg.cfg.lock().unwrap();
    let removed = cfg.devices.remove(&device_id).is_some();
    store::save(&cfg);
    json!({"ok": removed})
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
        *engine.on_scan.lock().unwrap() = Some(Box::new(move |code: &str, src: &str, device: &str| {
            let (typing, enter, whitelist) = {
                let cfg = eng.cfg.lock().unwrap();
                (cfg.typing_enabled, cfg.enter_suffix, cfg.focus_whitelist.clone())
            };
            let focused = gate::foreground_process();
            let route = if !typing {
                "disabled"
            } else if gate::allowed(&whitelist, &focused) {
                keytype::type_text(code, enter);
                "typed"
            } else {
                gate::copy_to_clipboard(code);
                "clipboard"
            };
            println!("[scan] {code}  src={src} dev={device} route={route} focused={focused:?}");
            let _ = std::io::stdout().flush();
        }));
    }
    let stop = Arc::new(AtomicBool::new(false));
    {
        let eng = engine.clone();
        let s = stop.clone();
        thread::spawn(move || {
            if let Err(err) = engine::serve_http(eng, port, s) {
                eprintln!("http server stopped: {err}");
            }
        });
    }
    {
        let name = engine.cfg.lock().unwrap().pc_name.clone();
        let s = stop.clone();
        let udp = json!({"svc": proto::SVC, "v": proto::V, "name": name, "ip": ip, "port": port});
        thread::spawn(move || {
            if let Err(err) = engine::serve_udp(udp, port, s) {
                eprintln!("udp responder stopped: {err}");
            }
        });
    }
    let svg = qr_svg(&payload);
    if !svg.is_empty() {
        let _ = std::fs::write(store::config_path().join("pair-qr.svg"), svg);
    }
    println!("ScanLink headless on {ip}:{port}");
    println!("pairing payload: {payload}");
    println!("pairing QR svg:  {}", store::config_path().join("pair-qr.svg").display());
    println!("Ctrl+C to stop.");
    loop {
        thread::sleep(Duration::from_millis(500));
    }
}

fn main() {
    if std::env::args().any(|arg| arg == "--quiet") {
        run_headless();
        return;
    }
    tauri::Builder::default()
        .plugin(tauri_plugin_opener::init())
        .setup(|app| {
            let handle = app.handle().clone();
            let cfg = store::load();
            let port = proto::PORT;
            let ip = lan_ip();
            let runtime = Arc::new(Runtime {
                cfg: engine::Engine::new(cfg),
                stop: Arc::new(AtomicBool::new(false)),
                ip: ip.clone(),
                port,
            });

            {
                let emitter = handle.clone();
                let cb_engine = runtime.cfg.clone();
                *runtime.cfg.on_scan.lock().unwrap() = Some(Box::new(move |code: &str, src: &str, device: &str| {
                    let (typing, enter, whitelist) = {
                        let cfg = cb_engine.cfg.lock().unwrap();
                        (cfg.typing_enabled, cfg.enter_suffix, cfg.focus_whitelist.clone())
                    };
                    let focused = gate::foreground_process();
                    let mut units = 0usize;
                    let mut copied = false;
                    let routed = match (typing, gate::allowed(&whitelist, &focused)) {
                        (false, _) => "disabled",
                        (true, true) => {
                            units = keytype::type_text(code, enter);
                            "typed"
                        }
                        (true, false) => {
                            copied = gate::copy_to_clipboard(code);
                            "clipboard"
                        }
                    };
                    *cb_engine.delivery.lock().unwrap() = Some(json!({
                        "route": routed,
                        "focused": focused,
                        "copied": copied,
                        "whitelist": whitelist,
                    }));
                    let _ = emitter.emit(
                        "scan",
                        json!({"code": code, "src": src, "device": device,
                               "typed": units, "route": routed,
                               "focused": focused, "copied": copied}),
                    );
                }));
            }

            let udp_payload = json!({"svc": proto::SVC, "v": proto::V, "name": runtime.cfg.cfg.lock().unwrap().pc_name, "ip": ip, "port": port});
            {
                let stop = runtime.stop.clone();
                let engine = runtime.cfg.clone();
                thread::spawn(move || {
                    if let Err(err) = engine::serve_http(engine, port, stop.clone()) {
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

            app.manage(runtime);
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            pair_payload, status, set_flags, set_whitelist, unpair
        ])
        .build(tauri::generate_context!())
        .expect("error while building scanlink")
        .run(|app, event| {
            if let tauri::RunEvent::Exit = event {
                if let Some(state) = app.try_state::<Arc<Runtime>>() {
                    state.stop.store(true, Ordering::Relaxed);
                }
            }
        });
}
