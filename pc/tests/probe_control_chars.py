"""Runtime probe: what lands in the focused window when a code carries control characters?"""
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

BASE = "http://127.0.0.1:49217"
CFG = pathlib.Path(os.environ["APPDATA"]) / "scanlink" / "config.json"
PAYLOAD = "BEFORE\r\nAFTER"


def http(path, data=None, headers=None):
    req = urllib.request.Request(f"{BASE}{path}", data=data, headers=headers or {})
    with urllib.request.urlopen(req, timeout=5) as resp:
        return json.loads(resp.read().decode("utf-8"))


def main():
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    cfg = json.loads(CFG.read_text("utf-8"))
    if not cfg.get("typing_enabled"):
        raise SystemExit("needs typing_enabled=true")
    if cfg.get("focus_whitelist"):
        raise SystemExit("needs empty focus_whitelist")
    if cfg.get("enter_suffix"):
        raise SystemExit("turn enter_suffix off first, otherwise the test proves nothing")

    def send():
        key = proto.unb64(cfg["secret"])
        dev = "ctrl-probe-" + uuid.uuid4().hex[:8]
        nonce = http("/nonce")["nonce"]
        auth = http("/auth", json.dumps({
            "device_id": dev, "name": "CtrlProbe", "nonce": nonce,
            "mac": proto.mac(key, nonce, dev, "CtrlProbe"),
        }).encode(), {"Content-Type": "application/json"})
        http("/scan", json.dumps({"code": PAYLOAD, "src": "camera"}).encode(),
             {"Content-Type": "application/json", "X-Sid": auth["sid"]})

    state = focuswin.capture(send, settle_ms=1200)
    got = state.get("text", "")
    print("sent   :", repr(PAYLOAD))
    print("arrived:", repr(got))
    print("enter_suffix setting: off")
    if not state.get("fg_ok") or not state.get("focus"):
        print("INCONCLUSIVE: probe lost focus")
        return 2
    if "\r" in got or "\n" in got:
        print("ISSUE: newline reached the window even though 补回车 is off")
        return 1
    print("OK: control characters did not reach the window")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
