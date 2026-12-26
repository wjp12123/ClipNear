use std::{mem::size_of, ptr::null_mut};
use windows_sys::{
    core::w,
    Win32::System::{DataExchange::*, Memory::*, RemoteDesktop::*},
};

pub fn unlocked() -> bool {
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

use crate::link::Content;
enum Clipboard {
    Text(String),
    Image(crate::picture::Source),
}
pub fn read(images: bool) -> Result<Content, u8> {
    if !unlocked() {
        return Err(2);
    }
    unsafe {
        if OpenClipboard(null_mut()) == 0 {
            return Err(4);
        }
        let result = read_open(images);
        CloseClipboard();
        if !unlocked() {
            return Err(2);
        }
        // Convert screenshots after releasing the system clipboard.
        match result? {
            Clipboard::Text(text) => Ok(Content::Text(text)),
            Clipboard::Image(source) => source.encode().map(Content::Image),
        }
    }
}

// Missing optional markers are neutral. A malformed or unreadable marker
// must never be interpreted as an explicit opt-in.
fn marker_allows(data: &[u8]) -> bool {
    data.get(..4) == Some(&1u32.to_le_bytes())
}
#[cfg(test)]
#[test]
fn privacy_marker_values() {
    assert!(marker_allows(&1u32.to_le_bytes()));
    assert!(marker_allows(&[1, 0, 0, 0, 0, 0, 0, 0]));
    for sample in [
        &[][..],
        &[1],
        &[1, 0, 0],
        &[0, 0, 0, 0],
        &[2, 0, 0, 0],
        &[1, 0, 1, 0],
    ] {
        assert!(!marker_allows(sample));
    }
}
unsafe fn read_open(images: bool) -> Result<Clipboard, u8> {
    // Respect clipboard-manager exclusions, including password manager hints.
    for name in [
        w!("ExcludeClipboardContentFromMonitorProcessing"),
        w!("Clipboard Viewer Ignore"),
    ] {
        let format = RegisterClipboardFormatW(name);
        if format == 0 || IsClipboardFormatAvailable(format) != 0 {
            return Err(5);
        }
    }
    for name in [
        w!("CanIncludeInClipboardHistory"),
        w!("CanUploadToCloudClipboard"),
    ] {
        let id = RegisterClipboardFormatW(name);
        if id == 0 {
            return Err(5);
        }
        if IsClipboardFormatAvailable(id) == 0 {
            continue;
        }
        let h = GetClipboardData(id);
        if h.is_null() || GlobalSize(h) < 4 {
            return Err(5);
        }
        let p = GlobalLock(h).cast::<u32>();
        if p.is_null() {
            return Err(5);
        }
        let allowed = marker_allows(std::slice::from_raw_parts(p.cast::<u8>(), 4));
        GlobalUnlock(h);
        if !allowed {
            return Err(5);
        }
    }
    const UNICODE_TEXT: u32 = 13;
    if images && IsClipboardFormatAvailable(UNICODE_TEXT) == 0 {
        return crate::picture::read_open().map(Clipboard::Image);
    }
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
    result.map(Clipboard::Text)
}
