import ctypes
import time
from ctypes import wintypes

INPUT_KEYBOARD = 1
KEYEVENTF_UNICODE = 0x0004
KEYEVENTF_KEYUP = 0x0002
VK_RETURN = 0x0D


class KEYBDINPUT(ctypes.Structure):
    _fields_ = [
        ("wVk", wintypes.WORD),
        ("wScan", wintypes.WORD),
        ("dwFlags", wintypes.DWORD),
        ("time", wintypes.DWORD),
        ("dwExtraInfo", ctypes.c_void_p),
    ]


class MOUSEINPUT(ctypes.Structure):
    _fields_ = [
        ("dx", wintypes.LONG), ("dy", wintypes.LONG), ("mouseData", wintypes.DWORD),
        ("dwFlags", wintypes.DWORD), ("time", wintypes.DWORD), ("dwExtraInfo", ctypes.c_void_p),
    ]


class HARDWAREINPUT(ctypes.Structure):
    _fields_ = [("uMsg", wintypes.DWORD), ("wParamL", wintypes.WORD), ("wParamH", wintypes.WORD)]


class INPUTUNION(ctypes.Union):
    _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT), ("hi", HARDWAREINPUT)]


class INPUT(ctypes.Structure):
    _fields_ = [("type", wintypes.DWORD), ("u", INPUTUNION)]


_user32 = ctypes.windll.user32
_user32.SendInput.argtypes = (wintypes.UINT, ctypes.POINTER(INPUT), ctypes.c_int)
_user32.SendInput.restype = wintypes.UINT


def _key(unit: int, up: bool) -> INPUT:
    item = INPUT()
    item.type = INPUT_KEYBOARD
    item.u.ki.wVk = 0
    item.u.ki.wScan = unit
    item.u.ki.dwFlags = KEYEVENTF_UNICODE | (KEYEVENTF_KEYUP if up else 0)
    return item


def _utf16_units(text: str) -> list:
    raw = text.encode("utf-16-le")
    return [raw[i] | (raw[i + 1] << 8) for i in range(0, len(raw), 2)]


def type_text(text: str, enter: bool = False, unit_gap_ms: int = 0) -> int:
    """Injects text into the focused window as Unicode keystrokes. Returns injected count."""
    events = []
    for unit in _utf16_units(text):
        events.append(_key(unit, False))
        events.append(_key(unit, True))
    if enter:
        down, up = INPUT(), INPUT()
        for item in (down, up):
            item.type = INPUT_KEYBOARD
            item.u.ki.wVk = VK_RETURN
        up.u.ki.dwFlags = KEYEVENTF_KEYUP
        events.extend((down, up))
    if not events:
        return 0
    if unit_gap_ms:
        for item in events:
            _user32.SendInput(1, ctypes.pointer(item), ctypes.sizeof(INPUT))
            time.sleep(unit_gap_ms / 1000.0)
        return len(events) // 2
    sent = _user32.SendInput(len(events), (INPUT * len(events))(*events), ctypes.sizeof(INPUT))
    return sent // 2
