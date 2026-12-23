"""Does concurrent scanning interleave keystrokes? Two codes fired at once into a focused EDIT."""
import json
import os
import pathlib
import sys
import threading
import urllib.request
import uuid

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from scanlink import proto  # noqa: E402
import focuswin  # noqa: E402

BASE = "http://127.0.0.1:49217"
CFG = pathlib.Path(os.environ["APPDATA"]) / "scanlink" / "config.json"
CODES = ["A" * 24, "B" * 24, "C" * 24, "D" * 24]


def http(path, data=None, headers=None):
    req = urllib.request.Request(f"{BASE}{path}", data=data, headers=headers or {})
    with urllib.request.urlopen(req, timeout=5) as resp:
        return json.loads(resp.read().decode("utf-8"))


def auth_client(label):
    cfg = json.loads(CFG.read_text("utf-8"))
    key = proto.unb64(cfg["secret"])
    dev = f"race-{label}-{uuid.uuid4().hex[:6]}"
    nonce = http("/nonce")["nonce"]
    mac = proto.mac(key, nonce, dev, label)
    auth = http("/auth", json.dumps({"device_id": dev, "name": label, "nonce": nonce, "mac": mac}).encode(),
                {"Content-Type": "application/json"})
    return auth["sid"]


def fire(codes):
    sids = [auth_client(f"op{i}") for i in range(len(codes))]
    barrier = threading.Barrier(len(codes))

    def worker(sid, code):
        barrier.wait()
        http("/scan", json.dumps({"code": code, "src": "camera"}).encode(),
             {"Content-Type": "application/json", "X-Sid": sid})

    threads = [threading.Thread(target=worker, args=(s, c)) for s, c in zip(sids, codes)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()


def main():
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    cfg = json.loads(CFG.read_text("utf-8"))
    if not cfg.get("typing_enabled") or cfg.get("focus_whitelist"):
        raise SystemExit("need typing_enabled=true and an empty focus_whitelist for this probe")

    ok = True
    for round_no in range(1, 4):
        state = focuswin.capture(lambda: fire(CODES), settle_ms=2000)
        got = state.get("text", "")
        if not state.get("fg_ok") or not state.get("focus"):
            print(f"round {round_no}: INCONCLUSIVE, probe lost focus")
            return 2
        # every code must arrive as one contiguous block of its own length
        blocks = []
        for ch in got:
            if blocks and blocks[-1][0] == ch:
                blocks[-1][1] += 1
            else:
                blocks.append([ch, 1])
        sizes = [(b[0], b[1]) for b in blocks]
        intact = all(b[0] in "ABCD" and b[1] == 24 for b in blocks) and len(blocks) == 4
        print(f"round {round_no}: blocks={sizes} -> {'intact' if intact else 'INTERLEAVED'}")
        ok = ok and intact
    print("PASS (each code stays one atomic batch)" if ok else "FAIL (keystrokes interleaved)")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
