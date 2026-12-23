use std::{mem::size_of, ptr::null_mut};
use windows_sys::{
    core::w,
    Win32::System::{DataExchange::*, Memory::*, RemoteDesktop::*},
};

fn unlocked() -> bool {
    unsafe {
        let mut buf = null_mut();
        let mut len = 0;
        if WTSQuerySessionInformationW(
            null_mut(),
            WTS_CURRENT_SESSION,
            WTSSessionInfoEx,
            &mut buf,
            &mut len,
        ) == 0
        {
            return false;
        }
        let ok = !buf.is_null() && len as usize >= size_of::<WTSINFOEXW>() && {
            let info = &*buf.cast::<WTSINFOEXW>();
            let state = &info.Data.WTSInfoExLevel1;
            info.Level == 1
                && state.SessionState == WTSActive
                && state.SessionFlags == WTS_SESSIONSTATE_UNLOCK as i32
        };
        WTSFreeMemory(buf.cast());
        ok
    }
}

pub fn read() -> Result<String, u8> {
    if !unlocked() {
        return Err(2);
    }
    unsafe {
        if OpenClipboard(null_mut()) == 0 {
            return Err(4);
        }
        let result = read_open();
        CloseClipboard();
        if !unlocked() {
            return Err(2);
        }
        result
    }
}

unsafe fn read_open() -> Result<String, u8> {
    // Respect clipboard-manager exclusions, including password manager hints.
    for name in [
        w!("ExcludeClipboardContentFromMonitorProcessing"),
        w!("Clipboard Viewer Ignore"),
        w!("CanIncludeInClipboardHistory"),
        w!("CanUploadToCloudClipboard"),
    ] {
        let format = RegisterClipboardFormatW(name);
        if format == 0 || IsClipboardFormatAvailable(format) != 0 {
            return Err(5);
        }
    }
    const UNICODE_TEXT: u32 = 13;
    let handle = GetClipboardData(UNICODE_TEXT);
    if handle.is_null() {
        return Err(3);
    }
    let len = (GlobalSize(handle) / 2).min(16385);
    let data = GlobalLock(handle).cast::<u16>();
    if data.is_null() {
        return Err(4);
    }
    let words = std::slice::from_raw_parts(data, len);
    let result = words
        .iter()
        .position(|&v| v == 0)
        .ok_or(6)
        .and_then(|end| String::from_utf16(&words[..end]).map_err(|_| 7));
    GlobalUnlock(handle);
    result
}
