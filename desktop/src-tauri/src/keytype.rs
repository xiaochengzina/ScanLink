/// Injects text into the currently focused window as Unicode keystrokes.
pub fn type_text(text: &str, enter: bool) -> usize {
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
        if inputs.is_empty() {
            return 0;
        }
        let sent = unsafe { SendInput(&inputs, size_of::<INPUT>() as i32) };
        (sent as usize) / 2
    }
    #[cfg(not(windows))]
    {
        let _ = (text, enter);
        0
    }
}
