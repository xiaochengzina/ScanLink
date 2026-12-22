"""Focus gate check: a non-matching whitelist must route the code to the clipboard, not the window."""
import json
import os
import pathlib
import subprocess
import sys
import time
import urllib.request
import uuid

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
from scanlink import proto  # noqa: E402

BASE = "http://127.0.0.1:49217"
CFG = pathlib.Path(os.environ["APPDATA"]) / "scanlink" / "config.json"
EXE = pathlib.Path(r"D:\Dev\code\scanlink\desktop\src-tauri\target\debug\desktop.exe")


def http(path, data=None, headers=None):
    req = urllib.request.Request(f"{BASE}{path}", data=data, headers=headers or {})
    with urllib.request.urlopen(req, timeout=5) as resp:
        return json.loads(resp.read().decode("utf-8"))


def restart(whitelist):
    subprocess.run(["powershell", "-NoProfile", "-Command",
                    "Stop-Process -Name desktop -Force -ErrorAction SilentlyContinue"], check=False)
    time.sleep(1.0)
    cfg = json.loads(CFG.read_text("utf-8"))
    cfg["typing_enabled"] = True
    cfg["focus_whitelist"] = whitelist
    cfg["devices"] = {}
    CFG.write_text(json.dumps(cfg, indent=2, ensure_ascii=False), "utf-8")
    subprocess.Popen([str(EXE)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    for _ in range(30):
        time.sleep(0.4)
        try:
            http("/info")
            return json.loads(CFG.read_text("utf-8"))
        except Exception:
            continue
    raise SystemExit("app did not come up")


def send(code):
    cfg = json.loads(CFG.read_text("utf-8"))
    secret = proto.unb64(cfg["secret"])
    device = "gate-" + uuid.uuid4().hex[:8]
    nonce = http("/nonce")["nonce"]
    auth = http("/auth", json.dumps({
        "device_id": device, "name": "GateProbe", "nonce": nonce,
        "mac": proto.mac(secret, nonce, device, "GateProbe"),
    }).encode(), {"Content-Type": "application/json"})
    return http("/scan", json.dumps({"code": code, "src": "gate"}).encode(),
                {"Content-Type": "application/json", "X-Sid": auth["sid"]})


def clipboard():
    out = subprocess.run(["powershell", "-NoProfile", "-Command", "Get-Clipboard"],
                         capture_output=True, text=True)
    return out.stdout.strip()


def main():
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    marker = f"GATE-{uuid.uuid4().hex[:12]}"

    restart(["definitely-not-running.exe"])
    sentinel = f"SENTINEL-{uuid.uuid4().hex[:8]}"
    subprocess.run(["powershell", "-NoProfile", "-Command", f"Set-Clipboard -Value '{sentinel}'"], check=False)
    send(marker)
    time.sleep(0.8)
    clip = clipboard()
    blocked = clip == marker
    print(f"blocked-by-whitelist : scan ok, clipboard={clip!r} (wanted {marker!r}) -> {'PASS' if blocked else 'FAIL'}")

    restart([])
    other = f"GATE-{uuid.uuid4().hex[:12]}"
    subprocess.run(["powershell", "-NoProfile", "-Command", f"Set-Clipboard -Value '{sentinel}'"], check=False)
    send(other)
    time.sleep(0.8)
    untouched = clipboard() == sentinel
    print(f"open-whitelist typed : clipboard untouched={untouched} -> {'PASS' if untouched else 'FAIL'}")

    subprocess.run(["powershell", "-NoProfile", "-Command",
                    "Stop-Process -Name desktop -Force -ErrorAction SilentlyContinue"], check=False)
    cfg = json.loads(CFG.read_text("utf-8"))
    cfg["typing_enabled"] = False
    cfg["devices"] = {}
    CFG.write_text(json.dumps(cfg, indent=2, ensure_ascii=False), "utf-8")
    print("app stopped, typing reset to off")
    return 0 if (blocked and untouched) else 1


if __name__ == "__main__":
    raise SystemExit(main())
