"""Drives the desktop app through the three label modes and reads back what was typed."""
import json
import os
import pathlib
import subprocess
import sys
import time
import urllib.request
import uuid

BASE = "http://127.0.0.1:49217"
CFG = pathlib.Path(os.environ["APPDATA"]) / "scanlink" / "config.json"
EXE = pathlib.Path(r"D:\Dev\code\scanlink\desktop\src-tauri\target\debug\desktop.exe")
PLAIN = "S:SN20261223|P:1299|M:i5-12400F|G:RX7800XT|N:测试备注"
CIPHER = "EWRH4NQWOOSKZLTOMZ6YHFHFR3TUGWLKOU6MB5JDTBRNCTEZVJC3QAMVU2LYT6XCALJ6YR3VIKK2DGKEWDWJONGHVYZA"


def http(path, data=None, headers=None):
    req = urllib.request.Request(f"{BASE}{path}", data=data, headers=headers or {})
    with urllib.request.urlopen(req, timeout=5) as resp:
        return json.loads(resp.read().decode("utf-8"))


def launch():
    subprocess.run(["powershell", "-NoProfile", "-Command",
                    "Stop-Process -Name desktop -Force -ErrorAction SilentlyContinue"], check=False)
    time.sleep(1.0)
    cfg = json.loads(CFG.read_text("utf-8"))
    cfg["typing_enabled"] = True
    cfg["enter_suffix"] = False
    cfg["focus_whitelist"] = ["nonexistent-xyz.exe"]
    cfg["devices"] = {}
    cfg["label_mode"] = "raw"
    cfg["label_key"] = "wms-label-default"
    cfg["label_field"] = "S"
    CFG.write_text(json.dumps(cfg, indent=2, ensure_ascii=False), "utf-8")
    subprocess.Popen([str(EXE)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    for _ in range(40):
        time.sleep(0.4)
        try:
            http("/info")
            return
        except Exception:
            continue
    raise SystemExit("app did not start")


def send(code):
    cfg = json.loads(CFG.read_text("utf-8"))
    secret = cfg["secret"]
    import base64
    key = base64.urlsafe_b64decode(secret + "=" * (-len(secret) % 4))
    device = "lbl-" + uuid.uuid4().hex[:6]
    nonce = http("/nonce")["nonce"]
    import hmac, hashlib
    joined = b"\x00".join(p.encode() for p in (nonce, device, "LabelProbe"))
    mac = base64.urlsafe_b64encode(hmac.new(key, joined, hashlib.sha256).digest()).decode().rstrip("=")
    auth = http("/auth", json.dumps({"device_id": device, "name": "LabelProbe",
                                     "nonce": nonce, "mac": mac}).encode(),
                {"Content-Type": "application/json"})
    return http("/scan", json.dumps({"code": code, "src": "label"}).encode(),
                {"Content-Type": "application/json", "X-Sid": auth["sid"]})


def clip():
    # PowerShell 5.1 writes the console in GBK, so Chinese would be mangled.
    # Round-trip through a UTF-8 file instead.
    probe = pathlib.Path(os.environ["TEMP"]) / "clip_probe.txt"
    if probe.exists():
        probe.unlink()
    subprocess.run(["powershell", "-NoProfile", "-Command",
                    f"Get-Clipboard | Out-File -FilePath '{probe}' -Encoding utf8"], check=False)
    for _ in range(20):
        if probe.exists():
            return probe.read_text("utf-8-sig").strip()
        time.sleep(0.2)
    return ""


def set_clip(value):
    assert all(ord(ch) < 128 for ch in value), "sentinels must be ASCII"
    subprocess.run(["powershell", "-NoProfile", "-Command", f"Set-Clipboard -Value '{value}'"], check=False)


def shot(name):
    script = r"C:\Users\xcz\AppData\Local\Temp\capwin2.ps1"
    subprocess.run(["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script],
                   capture_output=True)
    src = pathlib.Path(os.environ["TEMP"]) / "pcui.png"
    dst = pathlib.Path(os.environ["TEMP"]) / name
    if src.exists():
        src.replace(dst)
    return str(dst)


def main():
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    launch()

    set_clip("SENT-RAW")
    send(CIPHER)
    time.sleep(1.0)
    got = clip()
    print(f"[raw]   typed_text == cipher : {'PASS' if got == CIPHER else 'FAIL'}  got={got[:28]}...")

    shot("label_raw.png")

    res = http("/info")
    print("[raw]   /info paired:", res["paired"])

    # switch to field mode through the same code path the UI uses
    cfg = json.loads(CFG.read_text("utf-8"))
    cfg["label_mode"] = "field"
    cfg["label_field"] = "S"
    CFG.write_text(json.dumps(cfg, indent=2, ensure_ascii=False), "utf-8")
    subprocess.run(["powershell", "-NoProfile", "-Command",
                    "Stop-Process -Name desktop -Force -ErrorAction SilentlyContinue"], check=False)
    time.sleep(1.0)
    subprocess.Popen([str(EXE)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    for _ in range(40):
        time.sleep(0.4)
        try:
            http("/info")
            break
        except Exception:
            continue

    set_clip("SENT-FIELD")
    send(CIPHER)
    time.sleep(1.0)
    got = clip()
    print(f"[field] typed_text == SN20261223 : {'PASS' if got == 'SN20261223' else 'FAIL'}  got={got!r}")
    shot("label_field.png")

    cfg = json.loads(CFG.read_text("utf-8"))
    cfg["label_mode"] = "plain"
    CFG.write_text(json.dumps(cfg, indent=2, ensure_ascii=False), "utf-8")
    subprocess.run(["powershell", "-NoProfile", "-Command",
                    "Stop-Process -Name desktop -Force -ErrorAction SilentlyContinue"], check=False)
    time.sleep(1.0)
    subprocess.Popen([str(EXE)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    for _ in range(40):
        time.sleep(0.4)
        try:
            http("/info")
            break
        except Exception:
            continue

    set_clip("SENT-PLAIN")
    send(CIPHER)
    time.sleep(1.0)
    got = clip()
    print(f"[plain] typed_text == plaintext : {'PASS' if got == PLAIN else 'FAIL'}  got={got!r}")
    shot("label_plain.png")

    set_clip("SENT-NOTLABEL")
    send("HELLO123")
    time.sleep(1.0)
    got = clip()
    print(f"[plain] non-label falls back to raw : {'PASS' if got == 'HELLO123' else 'FAIL'}  got={got!r}")

    subprocess.run(["powershell", "-NoProfile", "-Command",
                    "Stop-Process -Name desktop -Force -ErrorAction SilentlyContinue"], check=False)
    cfg = json.loads(CFG.read_text("utf-8"))
    cfg["typing_enabled"] = False
    cfg["focus_whitelist"] = []
    cfg["label_mode"] = "raw"
    cfg["devices"] = {}
    CFG.write_text(json.dumps(cfg, indent=2, ensure_ascii=False), "utf-8")
    print("app stopped, config reset")


if __name__ == "__main__":
    main()
