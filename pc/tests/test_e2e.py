"""Simulates the phone side of the protocol against a real local server."""
import json
import os
import pathlib
import socket
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
os.environ["APPDATA"] = tempfile.mkdtemp(prefix="scanlink-test-")

from scanlink import discover, proto  # noqa: E402
from scanlink.config import defaults  # noqa: E402
from scanlink.server import Engine, make_server  # noqa: E402

UDP_PORT = 49219
FAILURES = []


def check(label, condition, detail=""):
    print(f"{'PASS' if condition else 'FAIL'}  {label}{'  ' + detail if detail else ''}")
    if not condition:
        FAILURES.append(label)


def request(port, method, path, body=None, sid=None):
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(f"http://127.0.0.1:{port}{path}", data=data, method=method)
    if sid:
        req.add_header("X-Sid", sid)
    try:
        with urllib.request.urlopen(req, timeout=3) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        return exc.code, json.loads(exc.read().decode("utf-8"))


def pair(port, secret, device_id, name):
    status, info = request(port, "GET", "/nonce")
    nonce = info["nonce"]
    proof = proto.mac(secret, nonce, device_id, name)
    return request(port, "POST", "/auth", {"device_id": device_id, "name": name, "nonce": nonce, "mac": proof})


def main():
    cfg = defaults()
    cfg["typing_enabled"] = False
    seen = []
    engine = Engine(cfg, lambda code, src, dev: seen.append((code, src, dev)))
    httpd = make_server(engine, cfg["pc_name"], "127.0.0.1", 0)
    port = httpd.server_address[1]
    threading.Thread(target=httpd.serve_forever, daemon=True).start()

    stop = threading.Event()
    threading.Thread(target=discover.serve,
                     args=(lambda: {"svc": proto.SVC, "v": proto.V, "name": "test", "port": port}, UDP_PORT, stop),
                     daemon=True).start()
    time.sleep(0.2)

    status, info = request(port, "GET", "/info")
    check("info reachable", status == 200 and info["paired"] is False, str(info))

    secret = proto.unb64(cfg["secret"])
    status, body = pair(port, b"wrong-secret", "dev-a", "PhoneA")
    check("bad proof rejected", status == 403, f"http={status}")

    status, body = pair(port, secret, "dev-a", "PhoneA")
    check("first pair accepted", status == 200 and body["paired"] is True, f"http={status}")
    sid = body.get("sid", "")
    dev_token = proto.unb64(body.get("token", ""))
    check("device token issued", len(body.get("token", "")) > 20)

    status, _ = request(port, "GET", "/nonce")
    status2, replay = request(port, "POST", "/auth", {"device_id": "dev-a", "name": "PhoneA",
                                                      "nonce": "never-issued", "mac": "x"})
    check("unknown nonce rejected", status2 == 403, f"http={status2}")

    status, body = request(port, "POST", "/scan", {"code": "17385624395037", "src": "camera"}, sid=sid)
    check("scan accepted", status == 200 and body.get("n") == 1, f"http={status}")
    check("scan reached callback", seen and seen[-1][0] == "17385624395037", str(seen[-1:]))
    check("last code in memory only", engine.last["code"] == "17385624395037")

    status, body = request(port, "POST", "/scan", {"code": "no-sid"})
    check("unauthenticated scan rejected", status == 401, f"http={status}")

    status, body = request(port, "POST", "/scan", {"code": ""}, sid=sid)
    check("empty code rejected", status == 400, f"http={status}")

    status, body = request(port, "GET", "/hb", sid=sid)
    check("heartbeat ok", status == 200 and body["device_id"] == "dev-a", f"http={status}")
    check("presence listed", any(d["device_id"] == "dev-a" for d in engine.online()))

    status, body = pair(port, dev_token, "dev-a", "PhoneA")
    check("re-pair with device token", status == 200 and body["paired"] is False, f"http={status}")

    status, body = pair(port, secret, "dev-b", "PhoneB")
    check("second device pairs", status == 200 and len(cfg["devices"]) == 2, f"http={status}")

    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.settimeout(1.0)
    sock.sendto(proto.discover_request(), ("127.0.0.1", UDP_PORT))
    try:
        data, _ = sock.recvfrom(4096)
        reply = json.loads(data.decode("utf-8"))
    except (socket.timeout, ValueError) as exc:
        reply = {"error": str(exc)}
    sock.close()
    check("udp discovery answers", reply.get("svc") == proto.SVC and reply.get("port") == port, str(reply))

    status, body = request(port, "POST", "/bye", {}, sid=sid)
    status2, _ = request(port, "GET", "/hb", sid=sid)
    check("bye drops session", status == 200 and status2 == 401, f"hb={status2}")

    persisted = json.loads((pathlib.Path(os.environ["APPDATA"]) / "scanlink" / "config.json").read_text("utf-8"))
    check("config stores no scanned codes", "17385624395037" not in json.dumps(persisted))
    check("config stores two devices", len(persisted["devices"]) == 2)

    stop.set()
    httpd.shutdown()
    print("\n" + ("ALL PASS" if not FAILURES else f"{len(FAILURES)} FAILED: {FAILURES}"))
    return 1 if FAILURES else 0


if __name__ == "__main__":
    raise SystemExit(main())
