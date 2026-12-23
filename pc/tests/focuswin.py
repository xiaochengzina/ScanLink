"""Real focus-window capture: opens a Win32 EDIT, focuses it, runs a callback, reads back."""
import ctypes
import sys
from ctypes import wintypes

user32 = ctypes.windll.user32
kernel32 = ctypes.windll.kernel32

WM_CREATE, WM_DESTROY, WM_TIMER, WM_GETTEXT = 0x0001, 0x0002, 0x0113, 0x000D
WS_CHILD, WS_VISIBLE, WS_OVERLAPPEDWINDOW = 0x40000000, 0x10000000, 0x00CF0000
ES_AUTOHSCROLL = 0x0004


class WNDCLASS(ctypes.Structure):
    _fields_ = [
        ("style", wintypes.UINT), ("lpfnWndProc", ctypes.c_void_p), ("cbClsExtra", ctypes.c_int),
        ("cbWndExtra", ctypes.c_int), ("hInstance", wintypes.HINSTANCE), ("hIcon", wintypes.HANDLE),
        ("hCursor", wintypes.HANDLE), ("hbrBackground", wintypes.HBRUSH), ("lpszMenuName", wintypes.LPCWSTR),
        ("lpszClassName", wintypes.LPCWSTR),
    ]


class MSG(ctypes.Structure):
    _fields_ = [("hwnd", wintypes.HWND), ("message", wintypes.UINT), ("wParam", wintypes.WPARAM),
                ("lParam", wintypes.LPARAM), ("time", wintypes.DWORD), ("pt_x", wintypes.LONG),
                ("pt_y", wintypes.LONG)]


WNDPROC = ctypes.WINFUNCTYPE(ctypes.c_long, wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM)
kernel32.GetModuleHandleW.restype = wintypes.HINSTANCE
user32.CreateWindowExW.restype = wintypes.HWND
user32.CreateWindowExW.argtypes = [wintypes.DWORD, wintypes.LPCWSTR, wintypes.LPCWSTR, wintypes.DWORD,
                                   ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int,
                                   wintypes.HWND, wintypes.HMENU, wintypes.HINSTANCE, wintypes.LPVOID]
user32.RegisterClassW.argtypes = [ctypes.POINTER(WNDCLASS)]
user32.RegisterClassW.restype = wintypes.ATOM
user32.UnregisterClassW.argtypes = [wintypes.LPCWSTR, wintypes.HINSTANCE]
user32.UnregisterClassW.restype = wintypes.BOOL
user32.SendMessageW.restype = ctypes.c_long
user32.SendMessageW.argtypes = [wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]
user32.SetTimer.argtypes = [wintypes.HWND, ctypes.c_size_t, wintypes.UINT, ctypes.c_void_p]
user32.GetForegroundWindow.restype = wintypes.HWND
user32.GetFocus.restype = wintypes.HWND
user32.DefWindowProcW.restype = ctypes.c_long
user32.DefWindowProcW.argtypes = [wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]

CLASS = "ScanLinkFocusProbe"
_state = {}


def _read_text(hwnd, capacity):
    buf = ctypes.create_unicode_buffer(capacity)
    user32.SendMessageW(hwnd, WM_GETTEXT, wintypes.WPARAM(len(buf)), ctypes.addressof(buf))
    return buf.value


def force_foreground(hwnd):
    fg = user32.GetForegroundWindow()
    if fg == hwnd:
        return True
    ftid = user32.GetWindowThreadProcessId(fg or hwnd, None)
    atid = kernel32.GetCurrentThreadId()
    user32.AttachThreadInput(atid, ftid, True)
    user32.ShowWindow(hwnd, 9)  # SW_RESTORE
    user32.BringWindowToTop(hwnd)
    user32.SetForegroundWindow(hwnd)
    user32.SetActiveWindow(hwnd)
    user32.AttachThreadInput(atid, ftid, False)
    return user32.GetForegroundWindow() == hwnd


def capture(apply_fn, settle_ms=600, capacity=512):
    """Runs apply_fn() while a fresh EDIT control holds focus, then returns what it received."""
    _state.clear()
    _state["tries"] = 0

    def on_msg(hwnd, msg, wparam, lparam):
        if msg == WM_CREATE:
            _state["hwnd"] = hwnd
            _state["edit"] = user32.CreateWindowExW(
                0, "EDIT", "", WS_CHILD | WS_VISIBLE | ES_AUTOHSCROLL,
                10, 10, 700, 40, hwnd, 1, kernel32.GetModuleHandleW(None), None)
            user32.SetTimer(hwnd, 1, 300, None)
            return 0
        if msg == WM_TIMER:
            if int(wparam) == 1:
                _state["tries"] += 1
                if not force_foreground(hwnd) and _state["tries"] < 8:
                    return 0
                user32.KillTimer(hwnd, 1)
                _state["fg_ok"] = user32.GetForegroundWindow() == hwnd
                user32.SetFocus(_state["edit"])
                _state["focus"] = user32.GetFocus() == _state["edit"]
                _state["applied"] = apply_fn()
                user32.SetTimer(hwnd, 2, settle_ms, None)
                return 0
            user32.KillTimer(hwnd, 2)
            _state["text"] = _read_text(_state["edit"], capacity)
            user32.PostQuitMessage(0)
            return 0
        if msg == WM_DESTROY:
            user32.PostQuitMessage(0)
            return 0
        return user32.DefWindowProcW(hwnd, msg, wparam, lparam)

    if not hasattr(sys.stdout, "_scanlink_utf8"):
        if hasattr(sys.stdout, "reconfigure"):
            sys.stdout.reconfigure(encoding="utf-8", errors="replace")
        sys.stdout._scanlink_utf8 = True

    proc = WNDPROC(on_msg)
    _state["proc"] = proc
    hinst = kernel32.GetModuleHandleW(None)
    cls = WNDCLASS(0, ctypes.cast(proc, ctypes.c_void_p), 0, 0, hinst, None, None, None, None, CLASS)
    if not user32.RegisterClassW(ctypes.byref(cls)):
        user32.UnregisterClassW(CLASS, hinst)
        user32.RegisterClassW(ctypes.byref(cls))
    hwnd = user32.CreateWindowExW(0, CLASS, "scanlink focus probe", WS_OVERLAPPEDWINDOW,
                                  120, 120, 760, 140, None, None, hinst, None)
    user32.ShowWindow(hwnd, 5)
    user32.SetForegroundWindow(hwnd)
    msg = MSG()
    while user32.GetMessageW(ctypes.byref(msg), None, 0, 0) > 0:
        user32.TranslateMessage(ctypes.byref(msg))
        user32.DispatchMessageW(ctypes.byref(msg))
    return _state
