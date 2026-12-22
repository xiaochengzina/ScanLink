"""End-to-end: HTTP scan -> running desktop app -> keystrokes into a real focused EDIT window."""
import json
import os
import pathlib
import sys
import urllib.request
import uuid

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from scanlink import proto  # noqa: E402
import focuswin  # noqa: E402

BASE = os.environ.get("SCANLINK_BASE", "http://127.0.0.1:49217")
CFG = pathlib.Path(os.environ["APPDATA"]) / "scanlink" / "config.json"
PAYLOAD = "SKU-17385624395037 测试😀 end"


def http(path, data=None, headers=None):
    req = urllib.request.Request(f"{BASE}{path}", data=data, headers=headers or {})
    with urllib.request.urlopen(req, timeout=5) as resp:
        return json.loads(resp.read().decode("utf-8"))


def deliver(code):
    cfg = json.loads(CFG.read_text("utf-8"))
    if not cfg.get("typing_enabled"):
        raise SystemExit("config has typing_enabled=false; enable it and restart the app")
    secret = proto.unb64(cfg["secret"])
    device = "focus-" + uuid.uuid4().hex[:8]
    nonce = http("/nonce")["nonce"]
    auth = http("/auth", json.dumps({
        "device_id": device, "name": "FocusProbe", "nonce": nonce,
        "mac": proto.mac(secret, nonce, device, "FocusProbe"),
    }).encode(), {"Content-Type": "application/json"})
    return http("/scan", json.dumps({"code": code, "src": "camera"}).encode(),
                {"Content-Type": "application/json", "X-Sid": auth["sid"]})


def main():
    state = focuswin.capture(lambda: deliver(PAYLOAD))
    print("payload   :", repr(PAYLOAD))
    print("read back :", repr(state.get("text", "")))
    print("scan http :", state.get("applied"))
    print("foreground ours:", state.get("fg_ok"), "  edit focused:", state.get("focus"))
    if not (state.get("fg_ok") and state.get("focus")):
        print("INCONCLUSIVE: probe window could not hold foreground focus")
        return 2
    ok = state.get("text") == PAYLOAD
    print("PASS" if ok else "FAIL: delivered text does not match")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
