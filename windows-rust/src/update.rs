use super::*;
use std::{ffi::OsString, io::Read, os::windows::ffi::OsStringExt};
use windows_sys::Win32::{Networking::WinHttp::*, UI::Controls::Dialogs::*};

use crate::link::BUILD;
const ERROR: &str = "检查失败，请检查网络或稍后再试。";
const INVALID: &str = "更新清单格式不正确，请稍后重试。";

pub struct Release {
    pub code: u32,
    pub version: String,
    pub notes: String,
    pub digest: String,
}

fn parse(data: &[u8]) -> Result<Release, &'static str> {
    let mut lines = std::str::from_utf8(data).map_err(|_| INVALID)?.lines();
    let code = lines
        .next()
        .ok_or(INVALID)?
        .parse::<u32>()
        .map_err(|_| INVALID)?;
    let version = lines.next().ok_or(INVALID)?;
    let notes = lines.next().ok_or(INVALID)?;
    let digest = lines.next().ok_or(INVALID)?;
    let apk = lines.next().ok_or(INVALID)?;
    if code == 0
        || version.is_empty()
        || version.len() > 32
        || !version
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-'))
        || notes.trim().is_empty()
        || notes.chars().any(char::is_control)
        || notes.chars().count() > 300
        || ![digest, apk]
            .iter()
            .all(|s| s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit()))
        || lines.next().is_some()
    {
        return Err(INVALID);
    }
    Ok(Release {
        code,
        version: version.into(),
        notes: notes.into(),
        digest: digest.into(),
    })
}

struct Http(*mut c_void);
impl Drop for Http {
    fn drop(&mut self) {
        unsafe {
            if !self.0.is_null() {
                WinHttpCloseHandle(self.0);
            }
        }
    }
}

// Called only on explicit request. No redirects, arbitrary download URLs or installation.
pub fn check() -> Result<Release, &'static str> {
    unsafe {
        let session = Http(WinHttpOpen(
            w!("ClipNear"),
            WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY,
            null(),
            null(),
            0,
        ));
        if session.0.is_null() || WinHttpSetTimeouts(session.0, 5000, 5000, 5000, 5000) == 0 {
            return Err(ERROR);
        }
        let host = Http(WinHttpConnect(
            session.0,
            w!("raw.githubusercontent.com"),
            443,
            0,
        ));
        if host.0.is_null() {
            return Err(ERROR);
        }
        let req = Http(WinHttpOpenRequest(
            host.0,
            w!("GET"),
            w!("/wjp12123/ClipNear/main/UPDATE.txt"),
            null(),
            null(),
            null(),
            WINHTTP_FLAG_SECURE,
        ));
        let never = WINHTTP_OPTION_REDIRECT_POLICY_NEVER;
        if req.0.is_null()
            || WinHttpSetOption(
                req.0,
                WINHTTP_OPTION_REDIRECT_POLICY,
                (&never as *const u32).cast(),
                4,
            ) == 0
            || WinHttpSendRequest(req.0, null(), 0, null(), 0, 0, 0) == 0
            || WinHttpReceiveResponse(req.0, null_mut()) == 0
        {
            return Err(ERROR);
        }
        let mut status = 0u32;
        let mut len = 4;
        if WinHttpQueryHeaders(
            req.0,
            WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
            null(),
            (&mut status as *mut u32).cast(),
            &mut len,
            null_mut(),
        ) == 0
        {
            return Err(ERROR);
        }
        match status {
            200 => (),
            404 => return Err("尚未发布更新清单，请稍后再试。"),
            _ => return Err(ERROR),
        }
        let mut data = [0u8; 2049];
        let mut n = 0;
        loop {
            let mut count = 0;
            if WinHttpReadData(
                req.0,
                data[n..].as_mut_ptr().cast(),
                (data.len() - n) as u32,
                &mut count,
            ) == 0
            {
                return Err(ERROR);
            }
            if count == 0 {
                return parse(&data[..n]);
            }
            n += count as usize;
            if n >= data.len() {
                return Err(INVALID);
            }
        }
    }
}

pub unsafe fn show(h: HWND, r: &Release) {
    let newer = r.code > BUILD;
    let title = if newer {
        "发现新版"
    } else {
        "未发现更高版本"
    };
    let prompt = format!(
        "{title}  {}\n\n{}\n\n下载后可点「校验文件」选择 EXE 核对 SHA-256。{}",
        r.version,
        r.notes,
        if newer {
            "\n现在打开下载链接吗？"
        } else {
            ""
        }
    );
    if MessageBoxW(
        h,
        wide(&prompt).as_ptr(),
        w!("ClipNear · 检查更新"),
        if newer {
            MB_YESNO | MB_DEFBUTTON2
        } else {
            MB_OK
        },
    ) == IDYES
        && newer
    {
        if ShellExecuteW(
            h,
            w!("open"),
            w!("https://github.com/wjp12123/ClipNear/raw/refs/heads/main/ClipNear.exe"),
            null(),
            null(),
            SW_SHOWNORMAL,
        ) as isize
            <= 32
        {
            MessageBoxW(h, w!("无法打开浏览器。"), w!("ClipNear"), MB_ICONERROR);
        }
    }
}

pub unsafe fn choose(h: HWND) -> Option<PathBuf> {
    let mut file = [0u16; 32768];
    let mut dialog = OPENFILENAMEW {
        lStructSize: size_of::<OPENFILENAMEW>() as u32,
        hwndOwner: h,
        lpstrFilter: w!("ClipNear EXE\0*.exe\0"),
        lpstrFile: file.as_mut_ptr(),
        nMaxFile: file.len() as u32,
        Flags: OFN_DONTADDTORECENT | OFN_NOCHANGEDIR | OFN_FILEMUSTEXIST,
        ..Default::default()
    };
    if GetOpenFileNameW(&mut dialog) == 0 {
        return None;
    }
    Some(OsString::from_wide(&file[..file.iter().position(|v| *v == 0)?]).into())
}
fn matches(bytes: &[u8], digest: &str) -> bool {
    crate::identity::hash(bytes).is_ok_and(|hash| {
        hash.iter()
            .map(|b| format!("{b:02x}"))
            .collect::<String>()
            .eq_ignore_ascii_case(digest)
    })
}
pub fn verify(path: PathBuf, digest: String) -> &'static str {
    let mut bytes = Vec::new();
    if std::fs::File::open(path)
        .and_then(|f| f.take(16 * 1024 * 1024 + 1).read_to_end(&mut bytes))
        .is_err()
    {
        return "无法读取所选文件。";
    }
    if bytes.len() <= 16 * 1024 * 1024 && matches(&bytes, &digest) {
        "SHA-256 与更新清单一致。"
    } else {
        "校验不符，请勿运行此文件。"
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn manifest_and_integrity() {
        let digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        let data = format!("16\n0.2.0\n更新说明\n{digest}\n{digest}\n");
        let r = parse(data.as_bytes()).unwrap();
        assert!(r.code > BUILD && matches(b"abc", &r.digest) && !matches(b"abd", &r.digest));
        for invalid in [
            data.replace(digest, "bad"),
            data.replace("0.2.0", "a/b"),
            data + "extra",
        ] {
            assert!(parse(invalid.as_bytes()).is_err());
        }
    }
}
