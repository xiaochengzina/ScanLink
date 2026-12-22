"""In-process SendInput check: inject from this process into our own focused EDIT."""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from scanlink import keytype  # noqa: E402
import focuswin  # noqa: E402

PAYLOAD = "SKU-17385624395037 测试😀 end"


def main():
    state = focuswin.capture(lambda: keytype.type_text(PAYLOAD))
    print("payload   :", repr(PAYLOAD))
    print("read back :", repr(state.get("text", "")))
    print("SendInput units:", state.get("applied"))
    print("foreground ours:", state.get("fg_ok"), "  edit focused:", state.get("focus"))
    if not (state.get("fg_ok") and state.get("focus")):
        print("INCONCLUSIVE: probe window could not hold foreground focus")
        return 2
    ok = state.get("text") == PAYLOAD
    print("PASS" if ok else "FAIL: injected text does not match payload")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
