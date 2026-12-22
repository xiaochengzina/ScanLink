import argparse
import json
import socket
import sys
import threading
import time
import urllib.request

from . import config, discover, keytype, proto
from .server import Engine, make_server


def lan_ip() -> str:
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.connect(("8.8.8.8", 80))
        return sock.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        sock.close()


def write_qr(payload: str, path: str) -> None:
    import qrcode

    code = qrcode.QRCode(border=2, box_size=8)
    code.add_data(payload)
    code.make(fit=True)
    code.make_image(fill_color="#E96235", back_color="#FFFFFF").save(path)


def firewall_commands(port: int):
    return [
        f'netsh advfirewall firewall add rule name="scanlink-tcp" dir=in action=allow protocol=TCP localport={port}',
        f'netsh advfirewall firewall add rule name="scanlink-udp" dir=in action=allow protocol=UDP localport={port}',
    ]


def _get(url: str, timeout: float = 2.0):
    with urllib.request.urlopen(url, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def cmd_probe(port: int) -> int:
    replies = discover.probe(port)
    print(json.dumps(replies, ensure_ascii=False, indent=2))
    return 0 if replies else 1


def cmd_status(port: int) -> int:
    try:
        print(json.dumps(_get(f"http://127.0.0.1:{port}/info"), ensure_ascii=False, indent=2))
        return 0
    except OSError as exc:
        print(f"no server answering on 127.0.0.1:{port}: {exc}")
        return 1


def cmd_serve(args) -> int:
    cfg = config.load()
    if args.name:
        cfg["pc_name"] = args.name
        config.save(cfg)
    if args.no_type:
        cfg["typing_enabled"] = False
    if args.enter:
        cfg["enter_suffix"] = True

    ip = lan_ip()
    payload = proto.pair_qr(cfg["pc_name"], ip, args.port, cfg["secret"])

    def on_scan(code, src, device_id):
        name = cfg["devices"].get(device_id, {}).get("name", device_id)
        if not cfg["typing_enabled"]:
            print(f"[scan] {code!r} from {name} src={src} (typing disabled)")
            return
        typed = keytype.type_text(code, enter=cfg["enter_suffix"], unit_gap_ms=args.gap)
        print(f"[scan] {code!r} from {name} src={src} -> typed {typed} units")

    engine = Engine(cfg, on_scan)
    httpd = make_server(engine, cfg["pc_name"], args.host, args.port)
    stop = threading.Event()
    threading.Thread(target=discover.serve, args=(lambda: {
        "svc": proto.SVC, "v": proto.V, "name": cfg["pc_name"], "ip": ip, "port": args.port,
    }, args.port, stop), daemon=True).start()

    if args.qr:
        write_qr(payload, args.qr)
        print(f"pairing QR written to {args.qr}")

    print(f"scanlink serving on {ip}:{args.port}  (name={cfg['pc_name']})")
    print(f"devices paired: {len(cfg['devices'])}  typing: {'on' if cfg['typing_enabled'] else 'off'}")
    print(f"pair payload: {payload}")
    if args.allow_firewall:
        for line in firewall_commands(args.port):
            print("run elevated once:", line)
    print("note: scanned text goes to whatever window holds focus right now.")
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        stop.set()
        httpd.shutdown()
    return 0


def main(argv=None) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    ap = argparse.ArgumentParser(prog="scanlink", description="LAN barcode bridge (phone -> focused window)")
    ap.add_argument("--port", type=int, default=proto.PORT)
    ap.add_argument("--host", default="")
    ap.add_argument("--name", help="PC name shown on the phone")
    ap.add_argument("--qr", metavar="PATH", help="write pairing QR as png")
    ap.add_argument("--no-type", action="store_true", help="receive codes without injecting keystrokes")
    ap.add_argument("--enter", action="store_true", help="send Enter after each code")
    ap.add_argument("--gap", type=int, default=0, help="ms between injected characters")
    ap.add_argument("--allow-firewall", action="store_true",
                    help="print the elevated netsh commands instead of serving")
    ap.add_argument("--probe", action="store_true", help="UDP discovery sweep, then exit")
    ap.add_argument("--status", action="store_true", help="query the local server, then exit")
    args = ap.parse_args(argv)

    if args.probe:
        return cmd_probe(args.port)
    if args.status:
        return cmd_status(args.port)
    if args.allow_firewall:
        for line in firewall_commands(args.port):
            print(line)
        return 0
    return cmd_serve(args)


if __name__ == "__main__":
    raise SystemExit(main())
