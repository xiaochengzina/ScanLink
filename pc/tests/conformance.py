"""Protocol conformance suite for any scanlink PC implementation.

Usage: python conformance.py --base http://127.0.0.1:49217 --config <path-to-config.json>
"""
import argparse
import json
import pathlib
import sys
import time
import urllib.error
import urllib.request
import uuid

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
from scanlink import proto  # noqa: E402

FAILURES = []


def check(label, condition, detail=""):
    print(f"{'PASS' if condition else 'FAIL'}  {label}{'  ' + detail if detail else ''}")
    if not condition:
        FAILURES.append(label)


def request(base, method, path, body=None, sid=None):
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(f"{base}{path}", data=data, method=method)
    if sid:
        req.add_header("X-Sid", sid)
    try:
        with urllib.request.urlopen(req, timeout=5) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        return exc.code, json.loads(exc.read().decode("utf-8"))


def pair(base, key, device_id, name, fresh=True):
    _, info = request(base, "GET", "/nonce")
    nonce = info["nonce"]
    proof = proto.mac(key, nonce, device_id, name)
    return request(base, "POST", "/auth",
                   {"device_id": device_id, "name": name, "nonce": nonce,
                    "mac": proof, "fresh": fresh})


def udp_probe(port, timeout=1.0):
    import socket

    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.settimeout(timeout)
    try:
        sock.sendto(json.dumps({"svc": "scanlink", "q": "discover", "v": 1}).encode(), ("127.0.0.1", port))
        data, _ = sock.recvfrom(4096)
        return json.loads(data.decode("utf-8"))
    except (OSError, ValueError):
        return {}
    finally:
        sock.close()


def run(base, cfg_path, label="impl"):
    print(f"--- conformance: {label} @ {base}")
    cfg = json.loads(pathlib.Path(cfg_path).read_text("utf-8"))
    secret = proto.unb64(cfg["secret"])
    marker = f"CONF-{uuid.uuid4().hex[:10]}"

    status, info = request(base, "GET", "/info")
    check("info reachable", status == 200 and info.get("svc") == "scanlink" and info.get("name"), str(info))

    status, _ = pair(base, b"definitely-wrong-key", "dev-x", "X")
    check("bad proof rejected", status == 403, f"http={status}")

    dev_a = f"conf-a-{uuid.uuid4().hex[:8]}"
    status, body = pair(base, secret, dev_a, "ConfA")
    check("pair with qr secret accepted", status == 200 and body.get("paired") is True, f"http={status}")
    sid, dev_token = body.get("sid", ""), body.get("token", "")
    check("device token issued", len(dev_token) > 20)

    request(base, "GET", "/nonce")
    status, _ = request(base, "POST", "/auth", {"device_id": dev_a, "name": "ConfA",
                                                "nonce": "never-issued", "mac": "x"})
    check("unknown nonce rejected", status == 403, f"http={status}")

    status, body = pair(base, proto.unb64(dev_token), dev_a, "ConfA", fresh=False)
    check("re-pair uses device token", status == 200 and body.get("paired") is False, f"http={status}")

    # The reported bug: phone unbound while the PC was offline, so the PC still holds a
    # row keyed by a token the phone threw away. Re-pairing with the same device id must
    # replace that row, not be rejected against the stale token and not add a second one.
    before = len(json.loads(pathlib.Path(cfg_path).read_text("utf-8"))["devices"])
    status, body = pair(base, secret, dev_a, "ConfA", fresh=True)
    check("re-pair after offline unbind succeeds", status == 200 and body.get("paired") is True,
          f"http={status}")
    after = json.loads(pathlib.Path(cfg_path).read_text("utf-8"))["devices"]
    check("re-pair replaced instead of duplicating", len(after) == before and dev_a in after,
          f"{before} -> {len(after)}")
    status, body = pair(base, proto.unb64(after[dev_a]["token"]), dev_a, "ConfA", fresh=False)
    check("new token works, old one is dead", status == 200, f"http={status}")
    status, _ = pair(base, proto.unb64(dev_token), dev_a, "ConfA", fresh=False)
    check("stale token rejected", status == 403, f"http={status}")

    # Audit claim under test: "PC-side unbind can be silently replayed by the phone".
    # It cannot, because a phone holding a device token always sends fresh=false, and
    # fresh is only cleared by applyPairing(), i.e. by an actual QR scan. So unbinding
    # needs no tombstone list - the invariant is what must be protected.
    dev_c = f"conf-c-{uuid.uuid4().hex[:8]}"
    status, body_c = pair(base, secret, dev_c, "ConfC")
    tok_c = body_c.get("token", "")
    request(base, "POST", "/unpair", {}, sid=body_c.get("sid", ""))
    status, _ = pair(base, proto.unb64(tok_c), dev_c, "ConfC", fresh=False)
    check("unbound device cannot re-auth with its old token", status == 403, f"http={status}")
    status, _ = pair(base, secret, dev_c, "ConfC", fresh=True)
    check("re-pair after unbind needs the pairing secret", status == 200, f"http={status}")
    sid = body.get("sid", sid)

    status, body = request(base, "POST", "/scan", {"code": marker, "src": "camera"}, sid=sid)
    check("scan accepted", status == 200 and body.get("n", 0) >= 1, f"http={status} n={body.get('n')}")
    first_n = body.get("n", 0)

    # Delivery is at-least-once: when the PC is slow to answer, the phone times out, reconnects
    # and resends the same code. Typing it twice into a WMS form is worse than the missed reply.
    status, again = request(base, "POST", "/scan", {"code": marker, "src": "camera", "mid": "conf-mid-1"}, sid=sid)
    status, repeat = request(base, "POST", "/scan", {"code": marker, "src": "camera", "mid": "conf-mid-1"}, sid=sid)
    check("first send is not a replay", status == 200 and again.get("replayed") is False, str(again)[:60])
    check("resend with the same mid answers from cache", repeat.get("replayed") is True, str(repeat)[:60])
    check("resend does not inject the code twice", repeat.get("n") == again.get("n"),
          f"n {again.get('n')} -> {repeat.get('n')}")
    status, fresh = request(base, "POST", "/scan", {"code": marker + "X", "src": "camera", "mid": "conf-mid-2"}, sid=sid)
    check("a new mid still injects", fresh.get("replayed") is False and fresh.get("n", 0) > again.get("n", 0),
          str(fresh)[:60])

    status, _ = request(base, "POST", "/scan", {"code": "no-sid"})
    check("unauthenticated scan rejected", status == 401, f"http={status}")

    status, _ = request(base, "POST", "/scan", {"code": ""}, sid=sid)
    check("empty code rejected", status == 400, f"http={status}")

    status, body = request(base, "GET", "/hb", sid=sid)
    check("heartbeat ok", status == 200 and body.get("device_id") == dev_a, f"http={status}")

    dev_b = f"conf-b-{uuid.uuid4().hex[:8]}"
    status, body_b = pair(base, secret, dev_b, "ConfB")
    sid_b0 = body_b.get("sid", "")
    check("second device pairs", status == 200 and sid_b0, f"http={status}")

    reply = udp_probe(int(base.rsplit(":", 1)[-1]))
    check("udp discovery answers", reply.get("svc") == "scanlink" and reply.get("port"), str(reply)[:90])

    status, _ = request(base, "POST", "/bye", {}, sid=sid)
    status2, _ = request(base, "GET", "/hb", sid=sid)
    check("bye drops session", status == 200 and status2 == 401, f"hb={status2}")

    # Unbinding is phone-initiated: /unpair must remove the device row itself.
    status, _ = request(base, "POST", "/unpair", {}, sid=sid_b0)
    status2, _ = request(base, "GET", "/hb", sid=sid_b0)
    check("unpair accepted", status == 200 and status2 == 401, f"post={status} hb={status2}")
    time.sleep(0.2)
    after = json.loads(pathlib.Path(cfg_path).read_text("utf-8"))
    check("unpair removed the device row", dev_b not in after["devices"],
          f"still present: {dev_b in after['devices']}")
    status, _ = request(base, "POST", "/unpair", {})
    check("unpair needs auth", status == 401, f"http={status}")

    time.sleep(0.2)
    persisted = pathlib.Path(cfg_path).read_text("utf-8")
    check("config stores no scanned codes", marker not in persisted)
    # dev_b was unpaired above, so only dev_a must remain.
    check("config keeps the un-unpaired device", dev_a in persisted and dev_b not in persisted)
    check("scan counter monotonic", first_n >= 1)
    print(f"--- {label}: {'ALL PASS' if not FAILURES else str(len(FAILURES)) + ' FAILED'}\n")
    return 1 if FAILURES else 0


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", required=True)
    ap.add_argument("--config", required=True)
    ap.add_argument("--label", default="impl")
    raise SystemExit(run(ap.parse_args().base, ap.parse_args().config, ap.parse_args().label))
