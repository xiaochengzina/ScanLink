import base64
import hashlib
import hmac
import json
import secrets
from urllib.parse import quote, parse_qs, urlparse

V = 1
SVC = "scanlink"
PORT = 49217


def b64(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


def unb64(text: str) -> bytes:
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


def token(nbytes: int = 16) -> str:
    return b64(secrets.token_bytes(nbytes))


def mac(key: bytes, *parts: str) -> str:
    return b64(hmac.new(key, b"\0".join(p.encode("utf-8") for p in parts), hashlib.sha256).digest())


def verify(key: bytes, expected: str, *parts: str) -> bool:
    if not expected:
        return False
    return hmac.compare_digest(mac(key, *parts), expected)


def pair_qr(pc_name: str, ip: str, port: int, secret_b64: str) -> str:
    return f"{SVC}://pair?v={V}&n={quote(pc_name)}&i={ip}&p={port}&s={secret_b64}"


def parse_pair_qr(text: str) -> dict:
    parsed = urlparse(text.strip())
    if parsed.scheme != SVC or parsed.netloc != "pair":
        raise ValueError("not a scanlink pairing code")
    q = {k: v[0] for k, v in parse_qs(parsed.query).items()}
    if int(q.get("v", 0)) != V or not q.get("s"):
        raise ValueError("unsupported pairing code version")
    return {"name": q.get("n", ""), "ip": q.get("i", ""), "port": int(q.get("p", PORT)), "secret": q["s"]}


def discover_request() -> bytes:
    return json.dumps({"svc": SVC, "q": "discover", "v": V}, separators=(",", ":")).encode()
