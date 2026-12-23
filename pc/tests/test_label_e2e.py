"""End-to-end: what the phone actually sends for ordinary codes vs a WMS label."""
import base64
import hashlib
import hmac
import json
import os
import pathlib
import subprocess
import time
import urllib.request
import uuid

BASE = "http://127.0.0.1:49217"
CFG = pathlib.Path(os.environ["APPDATA"]) / "scanlink" / "config.json"
CIPHER = ("EWRH4NQWOOSKZLTOMZ6YHFHFR3TUGWLKOU6MB5JDTBRNCTEZVJC3QAMVU2LYT6XCALJ6YR3VIKK2"
          "DGKEWDWJONGHVYZA")

CASES = [
    ("EAN-13", "6941487207563", "6941487207563"),
    ("Code128 asset tag", "ABC-1234", "ABC-1234"),
    ("URL with colons", "https://xcz.me/p?id=7&t=2", "https://xcz.me/p?id=7&t=2"),
    ("pipes, non-WMS keys", "MAT:77|LOT:9|SN:12345", "MAT:77|LOT:9|SN:12345"),
    ("single S-ish key", "SN:12345", "SN:12345"),
    ("WMS ciphertext", CIPHER, "SN20261223"),
    ("real label S+P only", "EWRB4SAXOSX6NT3GMN7M75A", "30379"),
    ("plaintext WMS label", "S:SN88|P:120|M:x", "SN88"),
]


def http(path, data=None, headers=None):
    req = urllib.request.Request(f"{BASE}{path}", data=data, headers=headers or {})
    with urllib.request.urlopen(req, timeout=5) as resp:
        return json.loads(resp.read().decode("utf-8"))


def clip(value=None):
    if value is not None:
        subprocess.run(["powershell", "-NoProfile", "-Command", f"Set-Clipboard -Value '{value}'"], check=False)
        return ""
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


def pair_phone():
    # A stale pairing from an earlier build would make the app treat the pairing code
    # as an ordinary payload, so start from an unpaired state.
    subprocess.run(["adb", "-s", "emulator-5554", "shell", "pm", "clear", "com.lan.scanlink"],
                   capture_output=True)
    time.sleep(2)
    # pm clear also drops the camera grant; without this a permission dialog sits on
    # top of the activity and every later inject is swallowed.
    subprocess.run(["adb", "-s", "emulator-5554", "shell", "pm", "grant",
                    "com.lan.scanlink", "android.permission.CAMERA"], capture_output=True)
    subprocess.run(["adb", "-s", "emulator-5554", "shell",
                    "am start -n com.lan.scanlink/.MainActivity"], capture_output=True)
    time.sleep(4)
    cfg = json.loads(CFG.read_text("utf-8"))
    payload = (f"scanlink://pair?v=1&n={cfg['pc_name']}&i=192.168.31.73&p=49217&s={cfg['secret']}")
    subprocess.run(["adb", "-s", "emulator-5554", "shell",
                    f"am start -n com.lan.scanlink/.MainActivity --es action inject --es code '{payload}'"],
                   capture_output=True)
    time.sleep(5)


def clear_phone():
    subprocess.run(["adb", "-s", "emulator-5554", "shell", "input", "tap", "720", "2396"], capture_output=True)
    time.sleep(1)


def inject(code):
    subprocess.run(["adb", "-s", "emulator-5554", "shell",
                    f"am start -n com.lan.scanlink/.MainActivity --es action inject --es code '{code}'"],
                   capture_output=True)
    time.sleep(2.5)


def main():
    pair_phone()
    failures = 0
    for name, given, want in CASES:
        clear_phone()
        clip("SENT-" + uuid.uuid4().hex[:8])
        inject(given)
        got = clip()
        ok = got == want
        failures += 0 if ok else 1
        print(f"{'PASS' if ok else 'FAIL'}  {name:24s} sent={given[:26]!r:30s} got={got!r}")
    print("\n" + ("ALL PASS" if not failures else f"{failures} FAILED"))
    cfg = json.loads(CFG.read_text("utf-8"))
    cfg["typing_enabled"] = True
    cfg["focus_whitelist"] = []
    CFG.write_text(json.dumps(cfg, indent=2, ensure_ascii=False), "utf-8")
    subprocess.run(["powershell", "-NoProfile", "-Command",
                    "Stop-Process -Name desktop -Force -ErrorAction SilentlyContinue"], check=False)
    print("probe whitelist removed")
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())
