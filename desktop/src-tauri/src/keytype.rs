/// Injects text into the currently focused window as Unicode keystrokes.
/// Returns (units injected, units attempted). SendInput yields 0 when the target
/// window runs elevated (UIPI blocks the injection), which must not be reported
/// to the operator as a successful keystroke.
pub fn type_text(text: &str, enter: bool) -> (usize, usize) {
    #[cfg(windows)]
    {
        use std::mem::size_of;
        use windows::Win32::UI::Input::KeyboardAndMouse::{
            SendInput, INPUT, INPUT_0, INPUT_KEYBOARD, KEYBDINPUT, KEYBD_EVENT_FLAGS,
            KEYEVENTF_KEYUP, KEYEVENTF_UNICODE, VK_RETURN,
        };

        let kb = |scan: u16, flags: KEYBD_EVENT_FLAGS| INPUT {
            r#type: INPUT_KEYBOARD,
            Anonymous: INPUT_0 {
                ki: KEYBDINPUT {
                    wVk: Default::default(),
                    wScan: scan,
                    dwFlags: flags,
                    time: 0,
                    dwExtraInfo: 0,
                },
            },
        };
        let vk = |flags: KEYBD_EVENT_FLAGS| INPUT {
            r#type: INPUT_KEYBOARD,
            Anonymous: INPUT_0 {
                ki: KEYBDINPUT {
                    wVk: VK_RETURN,
                    wScan: 0,
                    dwFlags: flags,
                    time: 0,
                    dwExtraInfo: 0,
                },
            },
        };

        let mut inputs: Vec<INPUT> = Vec::new();
        for unit in text.encode_utf16() {
            inputs.push(kb(unit, KEYEVENTF_UNICODE));
            inputs.push(kb(unit, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP));
        }
        if enter {
            inputs.push(vk(KEYBD_EVENT_FLAGS(0)));
            inputs.push(vk(KEYEVENTF_KEYUP));
        }
        let attempted = text.encode_utf16().count() + usize::from(enter);
        if inputs.is_empty() {
            return (0, 0);
        }
        let sent = unsafe { SendInput(&inputs, size_of::<INPUT>() as i32) };
        ((sent as usize) / 2, attempted)
    }
    #[cfg(not(windows))]
    {
        let _ = (text, enter);
        (0, 0)
    }
}
