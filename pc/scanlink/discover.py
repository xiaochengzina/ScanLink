import json
import socket
import threading
import time

from .proto import SVC, V


def serve(get_payload, port: int, stop: threading.Event) -> None:
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    sock.bind(("", port))
    sock.settimeout(0.5)
    while not stop.is_set():
        try:
            data, addr = sock.recvfrom(2048)
        except socket.timeout:
            continue
        except OSError:
            break
        try:
            req = json.loads(data.decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            continue
        if req.get("svc") != SVC or req.get("q") != "discover":
            continue
        try:
            sock.sendto(json.dumps(get_payload()).encode("utf-8"), addr)
        except OSError:
            continue
    sock.close()


def probe(port: int, timeout: float = 0.4) -> list:
    """One-shot LAN discovery, used by the CLI and by tests."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    sock.settimeout(timeout)
    found = {}
    for target in ("255.255.255.255", "<broadcast>"):
        try:
            sock.sendto(json.dumps({"svc": SVC, "q": "discover", "v": V}).encode(), (target, port))
        except OSError:
            continue
    end = time.time() + timeout
    while time.time() < end:
        try:
            data, addr = sock.recvfrom(4096)
        except (socket.timeout, OSError):
            break
        try:
            reply = json.loads(data.decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            continue
        if reply.get("svc") == SVC and reply.get("v") == V:
            reply["_from"] = addr[0]
            found[addr[0]] = reply
    sock.close()
    return list(found.values())
