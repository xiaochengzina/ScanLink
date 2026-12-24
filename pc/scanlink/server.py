import json
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from .config import save
from .proto import SVC, V, token, unb64, verify

NONCE_TTL = 60.0
SESSION_TTL = 12 * 3600.0
PRESENCE_TTL = 20.0
MAX_CODE = 4096
MID_TTL = 120.0
MID_WINDOW = 128


class Engine:
    """Holds pairing state. Scanned codes are never persisted."""

    def __init__(self, cfg, on_scan=None):
        self.cfg = cfg
        self.on_scan = on_scan or (lambda code, src, device_id: None)
        self._lock = threading.Lock()
        self._nonces = {}
        self.sessions = {}
        self.presence = {}
        self.last = None
        self.scans = 0
        self._recent = {}

    def _prune(self, now):
        for key in [k for k, t in self._nonces.items() if now - t > NONCE_TTL]:
            self._nonces.pop(key)
        for key in [k for k, (_, t) in self.sessions.items() if now - t > SESSION_TTL]:
            self.sessions.pop(key)

    def issue_nonce(self):
        value = token(16)
        with self._lock:
            self._prune(time.time())
            self._nonces[value] = time.time()
        return value

    def authenticate(self, device_id, name, nonce, proof):
        if not device_id or not nonce:
            return None
        now = time.time()
        with self._lock:
            self._prune(now)
            if self._nonces.pop(nonce, None) is None:
                return None
            device = self.cfg["devices"].get(device_id)
            key = unb64(device["token"]) if device else unb64(self.cfg["secret"])
            if not verify(key, proof, nonce, device_id, name):
                return None
            first_pair = device is None
            if first_pair:
                self.cfg["devices"][device_id] = {"name": name, "token": token(32)}
                save(self.cfg)
            sid = token(16)
            self.sessions[sid] = (device_id, now)
            self.presence[device_id] = now
            return {
                "sid": sid,
                "device_id": device_id,
                "token": self.cfg["devices"][device_id]["token"],
                "paired": first_pair,
            }

    def heartbeat(self, sid):
        now = time.time()
        with self._lock:
            session = self.sessions.get(sid)
            if not session or now - session[1] > SESSION_TTL:
                return None
            self.sessions[sid] = (session[0], now)
            self.presence[session[0]] = now
            return session[0]

    def scan(self, sid, code, src):
        now = time.time()
        with self._lock:
            session = self.sessions.get(sid)
            if not session or now - session[1] > SESSION_TTL:
                return None
            device_id = session[0]
            self.sessions[sid] = (device_id, now)
            self.presence[device_id] = now
            self.scans += 1
            self.last = {"code": code, "src": src, "device": device_id, "ts": now}
        self.on_scan(code, src, device_id)
        return {"ok": True, "n": self.scans}

    def scan_idempotent(self, sid, code, src, mid=""):
        """Delivery is at-least-once: the phone resends when the PC is slow to answer, so a
        repeat of the same mid must answer from the cache instead of injecting the code twice."""
        key = (mid or "")[:64]
        now = time.time()
        if key:
            with self._lock:
                hit = self._recent.get(key)
                if hit and now - hit[1] < MID_TTL:
                    return {**hit[0], "replayed": True}
        result = self.scan(sid, code, src)
        if result is None:
            return None
        if key:
            with self._lock:
                if len(self._recent) >= MID_WINDOW:
                    self._recent.pop(next(iter(self._recent)))
                self._recent[key] = (dict(result), now)
        result["replayed"] = False
        return result

    def drop(self, sid):
        with self._lock:
            self.sessions.pop(sid, None)

    def online(self):
        now = time.time()
        with self._lock:
            return [
                {"device_id": k, "name": self.cfg["devices"].get(k, {}).get("name", k), "age": round(now - t, 1)}
                for k, t in self.presence.items()
                if now - t < PRESENCE_TTL
            ]


class _Handler(BaseHTTPRequestHandler):
    engine = None
    server_name = "PC"
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def _send(self, status, payload):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _body(self):
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            return None
        if length <= 0 or length > 65536:
            return None
        try:
            return json.loads(self.rfile.read(length).decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            return None

    def _sid(self):
        return self.headers.get("X-Sid", "")

    def do_GET(self):
        if self.path == "/info":
            self._send(200, {"v": V, "svc": SVC, "name": self.server_name,
                             "paired": bool(self.engine.cfg["devices"])})
        elif self.path == "/nonce":
            self._send(200, {"nonce": self.engine.issue_nonce()})
        elif self.path == "/hb":
            device_id = self.engine.heartbeat(self._sid())
            if device_id is None:
                self._send(401, {"ok": False, "error": "needs_auth"})
            else:
                self._send(200, {"ok": True, "device_id": device_id, "server_time": time.time()})
        else:
            self._send(404, {"ok": False, "error": "not_found"})

    def do_POST(self):
        body = self._body()
        if body is None:
            self._send(400, {"ok": False, "error": "bad_body"})
            return
        if self.path == "/auth":
            result = self.engine.authenticate(
                str(body.get("device_id", "")), str(body.get("name", ""))[:64],
                str(body.get("nonce", "")), str(body.get("mac", "")),
            )
            if result is None:
                self._send(403, {"ok": False, "error": "auth_failed"})
            else:
                self._send(200, {"ok": True, **result})
        elif self.path == "/scan":
            code = body.get("code")
            if not isinstance(code, str) or not code or len(code) > MAX_CODE:
                self._send(400, {"ok": False, "error": "bad_code"})
                return
            result = self.engine.scan_idempotent(
                self._sid(), code, str(body.get("src", "camera"))[:16], str(body.get("mid", ""))[:64])
            if result is None:
                self._send(401, {"ok": False, "error": "needs_auth"})
            else:
                self._send(200, result)
        elif self.path == "/bye":
            self.engine.drop(self._sid())
            self._send(200, {"ok": True})
        else:
            self._send(404, {"ok": False, "error": "not_found"})


def make_server(engine: Engine, server_name: str, host: str = "", port: int = 49217):
    handler = type("Bound", (_Handler,), {"engine": engine, "server_name": server_name})
    httpd = ThreadingHTTPServer((host, port), handler)
    httpd.daemon_threads = True
    return httpd
