/// Focus gate: only inject keystrokes when an allowed process holds focus,
/// otherwise fall back to the clipboard so a code never lands in the wrong field.

#[cfg(windows)]
pub fn foreground_process() -> Option<String> {
    use windows::core::PWSTR;
    use windows::Win32::Foundation::CloseHandle;
    use windows::Win32::System::Threading::{
        OpenProcess, QueryFullProcessImageNameW, PROCESS_NAME_WIN32, PROCESS_QUERY_LIMITED_INFORMATION,
    };
    use windows::Win32::UI::WindowsAndMessaging::{GetForegroundWindow, GetWindowThreadProcessId};

    unsafe {
        let hwnd = GetForegroundWindow();
        if hwnd.is_invalid() {
            return None;
        }
        let mut pid: u32 = 0;
        GetWindowThreadProcessId(hwnd, Some(&mut pid as *mut u32));
        if pid == 0 {
            return None;
        }
        let handle = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid).ok()?;
        let mut buffer = [0u16; 512];
        let mut size = buffer.len() as u32;
        let queried = QueryFullProcessImageNameW(
            handle,
            PROCESS_NAME_WIN32,
            PWSTR(buffer.as_mut_ptr()),
            &mut size,
        );
        let _ = CloseHandle(handle);
        if queried.is_err() {
            return None;
        }
        let taken = (size as usize).min(buffer.len());
        let path = String::from_utf16_lossy(&buffer[..taken]);
        path.rsplit(['\\', '/']).next().map(|name| name.to_lowercase())
    }
}

#[cfg(not(windows))]
pub fn foreground_process() -> Option<String> {
    None
}

pub fn allowed(whitelist: &[String], current: &Option<String>) -> bool {
    if whitelist.is_empty() {
        return true;
    }
    match current {
        // Exact basename only. A suffix match would let the rule "notepad.exe" also
        // approve "fake-notepad.exe", which defeats the point of the gate.
        Some(name) => whitelist.iter().any(|rule| rule.to_lowercase() == *name),
        None => false,
    }
}

pub fn copy_to_clipboard(text: &str) -> bool {
    clipboard_win::set_clipboard_string(text).is_ok()
}
