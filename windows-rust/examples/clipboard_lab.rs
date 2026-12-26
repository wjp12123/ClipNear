// Windows-only integration test. All clipboard calls run on a new non-interactive
// window station. Fail closed before creating a window or touching any clipboard.
use std::{ffi::c_void, ptr::null_mut, time::Duration};
use windows_sys::{
    core::w,
    Win32::{
        Foundation::HWND,
        System::{DataExchange::*, Memory::*},
        UI::WindowsAndMessaging::*,
    },
};
type Handle = *mut c_void;
#[link(name = "user32")]
extern "system" {
    fn CreateWindowStationW(name: *const u16, flags: u32, access: u32, sa: Handle) -> Handle;
    fn SetProcessWindowStation(st: Handle) -> i32;
    fn GetProcessWindowStation() -> Handle;
    fn CreateDesktopW(
        name: *const u16,
        device: *const u16,
        mode: Handle,
        flags: u32,
        access: u32,
        sa: Handle,
    ) -> Handle;
    fn SetThreadDesktop(d: Handle) -> i32;
}
#[path = "../src/picture.rs"]
mod picture;
mod link {
    pub enum Content {
        Text(String),
        Image(Vec<u8>),
    }
}
#[allow(dead_code)]
mod desktop {
    include!("../src/desktop.rs");
    pub unsafe fn sample() -> Result<super::link::Content, u8> {
        assert_ne!(OpenClipboard(null_mut()), 0);
        let raw = read_open(true);
        CloseClipboard();
        match raw? {
            Clipboard::Text(s) => Ok(Content::Text(s)),
            Clipboard::Image(i) => i.encode().map(Content::Image),
        }
    }
}
unsafe fn set(id: u32, data: &[u8]) {
    let h = GlobalAlloc(GMEM_MOVEABLE | GMEM_ZEROINIT, data.len());
    assert!(!h.is_null());
    let p = GlobalLock(h);
    assert!(!p.is_null());
    std::ptr::copy_nonoverlapping(data.as_ptr(), p.cast(), data.len());
    GlobalUnlock(h);
    assert!(!SetClipboardData(id, h).is_null());
}
unsafe fn text(h: HWND, word: u8, flag: Option<u32>) {
    assert_ne!(OpenClipboard(h), 0);
    assert_ne!(EmptyClipboard(), 0);
    set(13, &[word, 0, 0, 0]);
    if let Some(value) = flag {
        set(
            RegisterClipboardFormatW(w!("CanIncludeInClipboardHistory")),
            &value.to_le_bytes(),
        )
    }
    CloseClipboard();
}
fn main() {
    unsafe {
        let initial = GetProcessWindowStation();
        let name: Vec<u16> = format!(
            "ClipNearLab-{}-{}\0",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        )
        .encode_utf16()
        .collect();
        let station = CreateWindowStationW(name.as_ptr(), 0, 0x2f, null_mut());
        if station.is_null() || station == initial {
            eprintln!(
                "SKIP isolated clipboard: {}",
                std::io::Error::last_os_error()
            );
            return;
        }
        assert_ne!(SetProcessWindowStation(station), 0);
        let desk = CreateDesktopW(w!("Lab"), null_mut(), null_mut(), 0, 0x10000000, null_mut());
        assert!(!desk.is_null());
        assert_ne!(SetThreadDesktop(desk), 0);
        assert_eq!(GetProcessWindowStation(), station);
        let h = CreateWindowExW(
            0,
            w!("STATIC"),
            w!("ClipNear Lab"),
            0,
            0,
            0,
            1,
            1,
            null_mut(),
            null_mut(),
            null_mut(),
            null_mut(),
        );
        assert!(!h.is_null());
        assert_eq!(CountClipboardFormats(), 0);
        for flag in [0, 1, 2] {
            text(h, b'A', Some(flag));
            assert_eq!(
                matches!(desktop::sample(),Ok(link::Content::Text(t)) if t=="A"),
                flag == 1
            );
        }
        let mut dib = vec![0; 44];
        dib[0] = 40;
        dib[4] = 1;
        dib[8] = 1;
        dib[12] = 1;
        dib[14] = 24;
        dib[40..].copy_from_slice(&[16, 32, 48, 0]);
        assert_ne!(OpenClipboard(h), 0);
        assert_ne!(EmptyClipboard(), 0);
        set(8, &dib);
        CloseClipboard();
        let Ok(link::Content::Image(png)) = desktop::sample() else {
            panic!("DIB read failed")
        };
        let pic = picture::decode(png).unwrap();
        assert_eq!(pic.size, (1, 1));
        assert_eq!(&pic.dib[124..127], &[16, 32, 48]);
        for replace in [false, true] {
            text(h, b'A', None);
            let backup = picture::backup().unwrap();
            assert!(backup.restorable());
            let seq = backup.write(h, &pic).unwrap();
            assert_eq!(seq, GetClipboardSequenceNumber());
            assert_ne!(IsClipboardFormatAvailable(17), 0);
            assert!(matches!(desktop::sample(), Err(5)));
            if replace {
                text(h, b'B', None)
            }
            std::thread::sleep(Duration::from_millis(2150));
            let expected = if replace { "B" } else { "A" };
            assert!(matches!(desktop::sample(),Ok(link::Content::Text(t)) if t==expected));
        }
        DestroyWindow(h);
        println!("PASS private window station: DIB, PNG, flags, restore, concurrent copy");
    }
}
