import json
import os
import pathlib

from .proto import b64, SVC, V

import secrets


def state_dir() -> pathlib.Path:
    root = os.environ.get("APPDATA") or str(pathlib.Path.home())
    path = pathlib.Path(root) / SVC
    path.mkdir(parents=True, exist_ok=True)
    return path


def _path() -> pathlib.Path:
    return state_dir() / "config.json"


def defaults() -> dict:
    return {
        "v": V,
        "pc_name": os.environ.get("COMPUTERNAME", "PC"),
        "secret": b64(secrets.token_bytes(32)),
        "devices": {},
        "typing_enabled": True,
        "enter_suffix": False,
    }


def load() -> dict:
    path = _path()
    if path.exists():
        try:
            cfg = json.loads(path.read_text("utf-8"))
            if cfg.get("secret") and cfg.get("devices") is not None:
                return cfg
        except (ValueError, OSError):
            pass
    cfg = defaults()
    save(cfg)
    return cfg


def save(cfg: dict) -> None:
    _path().write_text(json.dumps(cfg, indent=2, ensure_ascii=False), "utf-8")
