#[path = "hotkey.rs"]
mod hotkey;
#[path = "update.rs"]
mod update;
const UPDATED: u32 = WM_APP + 9;
use crate::link::{self, Link};
use std::{
    ffi::c_void,
    io,
    mem::size_of,
    net::Ipv4Addr,
    os::windows::ffi::OsStrExt,
    path::PathBuf,
    ptr::{null, null_mut},
    sync::{mpsc, Arc, OnceLock},
    time::{Duration, Instant},
};
use windows_sys::{
    core::w,
    Win32::{
        Foundation::*,
        Graphics::Gdi::{
            CreateFontIndirectW, DeleteObject, FillRect, GetObjectW, GetStockObject,
            InvalidateRect, SetBkColor, SetTextColor, BLACK_BRUSH, LOGFONTW, WHITE_BRUSH,
        },
        NetworkManagement::IpHelper::*,
        Networking::WinSock::AF_INET,
        System::{LibraryLoader::GetModuleHandleW, Registry::*},
        UI::{Input::KeyboardAndMouse::*, Shell::*, WindowsAndMessaging::*},
    },
};
const TRAY: u32 = WM_APP + 1;
const CHANGE: u32 = WM_APP + 2;
const PROBE: u32 = WM_APP + 3;
const ACTION: u32 = WM_APP + 4;
const REPLY: u32 = WM_APP + 5;
const RESTORE: u32 = WM_APP + 6;
const TRAY_ACTION: u32 = WM_APP + 7;
pub const OPEN: u32 = WM_APP + 8;
pub const TITLE: *const u16 = w!("ClipNear  ·  Rust 0.4.0-test2");
static TASKBAR: OnceLock<u32> = OnceLock::new();
const RUN: *const u16 = w!("Software\\Microsoft\\Windows\\CurrentVersion\\Run");
fn wide(s: &str) -> Vec<u16> {
    s.encode_utf16().chain([0]).collect()
}
fn fill(buf: &mut [u16], s: &str) {
    for (out, c) in buf.iter_mut().zip(s.encode_utf16()) {
        *out = c
    }
}
fn startup_command() -> io::Result<Vec<u16>> {
    let exe = std::env::current_exe()?;
    Ok([34]
        .into_iter()
        .chain(exe.as_os_str().encode_wide())
        .chain(wide("\" --tray"))
        .collect())
}
fn at_login() -> bool {
    let Ok(cmd) = startup_command() else {
        return false;
    };
    let mut buf = vec![0u16; cmd.len()];
    let mut n = (buf.len() * 2) as u32;
    unsafe {
        RegGetValueW(
            HKEY_CURRENT_USER,
            RUN,
            w!("ClipNear"),
            RRF_RT_REG_SZ,
            null_mut(),
            buf.as_mut_ptr().cast(),
            &mut n,
        ) == 0
            && buf == cmd
    }
}
fn toggle_login() -> bool {
    let Ok(cmd) = startup_command() else {
        return false;
    };
    unsafe {
        if at_login() {
            RegDeleteKeyValueW(HKEY_CURRENT_USER, RUN, w!("ClipNear")) == 0
        } else {
            RegSetKeyValueW(
                HKEY_CURRENT_USER,
                RUN,
                w!("ClipNear"),
                REG_SZ,
                cmd.as_ptr().cast(),
                (cmd.len() * 2) as u32,
            ) == 0
        }
    }
}

fn addresses() -> Vec<String> {
    let mut size = 0;
    unsafe {
        GetIpAddrTable(null_mut(), &mut size, 0);
        if size < 4 {
            return Vec::new();
        }
        let mut buf = vec![0u32; (size as usize).div_ceil(4)];
        if GetIpAddrTable(buf.as_mut_ptr().cast(), &mut size, 0) != 0 {
            return Vec::new();
        }
        let rows = std::slice::from_raw_parts(
            buf.as_ptr().add(1).cast::<MIB_IPADDRROW_XP>(),
            buf[0] as usize,
        );
        let mut ips = Vec::new();
        for row in rows {
            let ip = Ipv4Addr::from(row.dwAddr.to_ne_bytes());
            if ip.is_loopback() || !link::local(ip.into()) {
                continue;
            }
            let mut nic = MIB_IFROW {
                dwIndex: row.dwIndex,
                ..Default::default()
            };
            if GetIfEntry(&mut nic) != 0 {
                continue;
            }
            let rank = match nic.dwType {
                71 => 0,
                6 => 1,
                _ => 2,
            };
            ips.push((rank, ip));
        }
        ips.sort_by_key(|entry| entry.0);
        ips.iter().take(3).map(|(_, a)| a.to_string()).collect()
    }
}

use qrcodegen::{QrCode, QrCodeEcc};
thread_local! {
    static QR: std::cell::RefCell<Option<QrCode>> = const {std::cell::RefCell::new(None)};
}
unsafe fn paint_qr(item: &windows_sys::Win32::UI::Controls::DRAWITEMSTRUCT) {
    let r = item.rcItem;
    FillRect(item.hDC, &r, GetStockObject(WHITE_BRUSH));
    QR.with_borrow(|value| {
        let Some(q) = value else { return };
        let n = q.size();
        let scale = (r.right - r.left).min(r.bottom - r.top) / (n + 8);
        let x0 = (r.left + r.right - n * scale) / 2;
        let y0 = (r.top + r.bottom - n * scale) / 2;
        let ink = GetStockObject(BLACK_BRUSH);
        for y in 0..n {
            for x in 0..n {
                if q.get_module(x, y) {
                    let left = x0 + x * scale;
                    let top = y0 + y * scale;
                    FillRect(
                        item.hDC,
                        &RECT {
                            left,
                            top,
                            right: left + scale,
                            bottom: top + scale,
                        },
                        ink,
                    );
                }
            }
        }
    });
}
fn focus() -> Option<(HWND, HWND)> {
    let mut g = GUITHREADINFO {
        cbSize: size_of::<GUITHREADINFO>() as u32,
        ..Default::default()
    };
    unsafe {
        let target = GetForegroundWindow();
        (GetGUIThreadInfo(0, &mut g) != 0
            && !target.is_null()
            && !g.hwndFocus.is_null()
            && target == g.hwndActive)
            .then_some((target, g.hwndFocus))
    }
}
fn keys_up(key: i32) -> bool {
    [16, 17, 18, 91, 92, key]
        .into_iter()
        .all(|k| unsafe { GetAsyncKeyState(k) >= 0 })
}
fn inputs(text: &str) -> Vec<INPUT> {
    text.encode_utf16()
        .flat_map(|unit| {
            [0, KEYEVENTF_KEYUP].map(move |flag| INPUT {
                r#type: INPUT_KEYBOARD,
                Anonymous: INPUT_0 {
                    ki: KEYBDINPUT {
                        wScan: unit,
                        dwFlags: KEYEVENTF_UNICODE | flag,
                        ..Default::default()
                    },
                },
            })
        })
        .collect()
}
struct Target {
    key: i32,
    peer: Arc<link::Peer>,
    windows: (HWND, HWND),
    when: Instant,
}
impl Target {
    fn waiting(&self) -> bool {
        self.when.elapsed() < Duration::from_millis(2200)
            && focus() == Some(self.windows)
            && !keys_up(self.key)
    }
    unsafe fn paste_image(&self, h: HWND, link: &Link, image: &crate::picture::Picture) -> bool {
        let ready = || {
            self.when.elapsed() < Duration::from_secs(35)
                && link.is_current(&self.peer)
                && crate::desktop::unlocked()
                && keys_up(self.key)
                && focus() == Some(self.windows)
        };
        if !ready() {
            return false;
        }
        let Some(previous) = crate::picture::backup() else {
            return false;
        };
        if !previous.restorable() {
            let msg = format!(
                "收到 {} × {} 图片。粘贴会替换电脑剪贴板，原内容无法自动恢复。继续吗？",
                image.size.0, image.size.1
            );
            if MessageBoxW(
                self.windows.0,
                wide(&msg).as_ptr(),
                w!("ClipNear · 粘贴图片"),
                MB_YESNO | MB_DEFBUTTON2 | MB_ICONWARNING,
            ) != IDYES
            {
                return false;
            }
        }
        if !ready() {
            return false;
        }
        let Some(seq) = previous.write(h, image) else {
            return false;
        };
        let events = [
            (17, 0),
            (86, 0),
            (86, KEYEVENTF_KEYUP),
            (17, KEYEVENTF_KEYUP),
        ]
        .map(|(key, flags)| INPUT {
            r#type: INPUT_KEYBOARD,
            Anonymous: INPUT_0 {
                ki: KEYBDINPUT {
                    wVk: key,
                    dwFlags: flags,
                    ..Default::default()
                },
            },
        });
        ready()
            && seq != 0
            && windows_sys::Win32::System::DataExchange::GetClipboardSequenceNumber() == seq
            && SendInput(4, events.as_ptr(), size_of::<INPUT>() as i32) == 4
    }
    fn send(&self, value: &str) -> bool {
        if !link::valid(value) || focus() != Some(self.windows) || !keys_up(self.key) {
            return false;
        }
        let events = inputs(value);
        let n = events.len() as u32;
        self.when.elapsed() <= Duration::from_secs(4)
            && keys_up(self.key)
            && focus() == Some(self.windows)
            && unsafe { SendInput(n, events.as_ptr(), size_of::<INPUT>() as i32) == n }
    }
}
fn icon(hwnd: HWND) -> NOTIFYICONDATAW {
    NOTIFYICONDATAW {
        cbSize: size_of::<NOTIFYICONDATAW>() as u32,
        hWnd: hwnd,
        uID: 1,
        ..Default::default()
    }
}
fn notice(hwnd: HWND, message: &str) {
    let mut data = icon(hwnd);
    data.uFlags = NIF_INFO;
    data.dwInfoFlags = NIIF_INFO;
    fill(&mut data.szInfoTitle, "ClipNear · Rust");
    fill(&mut data.szInfo, message);
    unsafe {
        Shell_NotifyIconW(NIM_MODIFY, &data);
    }
}
unsafe extern "system" fn dialog(h: HWND, msg: u32, wp: usize, _lp: isize) -> isize {
    match msg {
        WM_INITDIALOG => 1,
        WM_CTLCOLORDLG => GetStockObject(WHITE_BRUSH) as isize,
        WM_CTLCOLORSTATIC => {
            let color = match GetDlgCtrlID(_lp as HWND) {
                110 | 113 | 118 | 126 => 0x005f6900,
                111 => 0x00312a14,
                _ => 0x00685847,
            };
            SetTextColor(wp as _, color);
            SetBkColor(wp as _, 0xffffff);
            GetStockObject(WHITE_BRUSH) as isize
        }
        WM_DRAWITEM if wp == 117 && _lp != 0 => {
            paint_qr(&*(_lp as *const _));
            1
        }
        TRAY => {
            PostMessageW(h, TRAY_ACTION, wp, _lp);
            1
        }
        x if x != 0 && TASKBAR.get() == Some(&x) => {
            PostMessageW(h, RESTORE, 0, 0);
            1
        }
        WM_COMMAND if wp >> 16 == 0 => {
            PostMessageW(h, ACTION, wp & 0xffff, 0);
            1
        }
        WM_CLOSE => {
            PostMessageW(h, ACTION, 2, 0);
            1
        }
        WM_POWERBROADCAST if matches!(wp, 7 | 18) => {
            PostMessageW(h, PROBE, 0, 0);
            1
        }
        _ => 0,
    }
}
unsafe extern "system" fn network(
    h: *const c_void,
    _row: *const MIB_UNICASTIPADDRESS_ROW,
    _kind: MIB_NOTIFICATION_TYPE,
) {
    PostMessageW(h.cast_mut(), PROBE, 0, 0);
}
#[derive(Clone, Copy, PartialEq)]
enum Status {
    Waiting,
    Checking,
    Online,
    Error,
    Standby,
}
impl Status {
    fn text(self) -> &'static str {
        match self {
            Self::Standby => "手机待机",
            Self::Waiting => "等待设备",
            Self::Checking => "正在检测",
            Self::Online => "已连接",
            Self::Error => "需要检查",
        }
    }
    unsafe fn icon(self) -> HICON {
        // Distinct symbols keep the states legible without relying on colour.
        let mut pixels = [0u32; 32 * 32];
        let mut mask = [0xffu8; 128];
        for (i, pixel) in pixels.iter_mut().enumerate() {
            let x = (i % 32) as i32 - 16;
            let y = (i / 32) as i32 - 16;
            let r = x * x + y * y;
            if r > 225 {
                continue;
            }
            let (rgb, mark) = match self {
                Self::Standby => (
                    0x3768af,
                    r < 95 && (x - 5) * (x - 5) + (y + 5) * (y + 5) > 70,
                ),
                Self::Waiting => (0x566879, x.abs() <= 8 && y.abs() <= 2),
                Self::Checking => (0xbf6500, (32..=90).contains(&r) && !(x > 0 && y < 0)),
                Self::Online => (
                    0x007b68,
                    (-9..=-3).contains(&x) && (y - x - 8).abs() <= 3
                        || (-3..=9).contains(&x) && (y + x - 2).abs() <= 3,
                ),
                Self::Error => (
                    0xc13239,
                    x.abs() <= 2 && ((-9..=2).contains(&y) || (6..=9).contains(&y)),
                ),
            };
            *pixel = if mark { 0xffffffff } else { 0xff000000 | rgb };
            mask[i / 8] &= !(0x80 >> (i % 8));
        }
        CreateIcon(
            null_mut(),
            32,
            32,
            1,
            32,
            mask.as_ptr(),
            pixels.as_ptr().cast(),
        )
    }
}
unsafe fn title_font(h: HWND) -> windows_sys::Win32::Graphics::Gdi::HFONT {
    let mut lf = LOGFONTW::default();
    let base = SendDlgItemMessageW(h, 110, WM_GETFONT, 0, 0);
    GetObjectW(
        base as _,
        size_of::<LOGFONTW>() as i32,
        (&mut lf as *mut LOGFONTW).cast(),
    );
    lf.lfHeight = lf.lfHeight * 13 / 10;
    lf.lfWeight = 650;
    let font = CreateFontIndirectW(&lf);
    if !font.is_null() {
        for id in [110, 111, 118] {
            SendDlgItemMessageW(h, id, WM_SETFONT, font as usize, 1);
        }
    }
    font
}
struct Panel {
    h: HWND,
    link: Arc<Link>,
    icons: [HICON; 5],
    hotkey: hotkey::Hotkey,
}
impl Panel {
    fn refresh(&self, add: bool) -> bool {
        let state = self.link.view();
        let mut data = icon(self.h);
        data.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP;
        data.uCallbackMessage = TRAY;
        let status = if self.hotkey.id == 0 || state.timed_out {
            Status::Error
        } else if state.checking {
            Status::Checking
        } else if state.usb_sleep {
            Status::Standby
        } else if state.online {
            Status::Online
        } else {
            Status::Waiting
        };
        let info = if self.hotkey.id == 0 {
            "快捷键不可用".into()
        } else if state.timed_out {
            "手机响应超时".into()
        } else if state.usb_sleep && !state.checking {
            "USB · 手机熄屏，等待唤醒".into()
        } else if state.usb && state.online && !state.checking {
            if state.switches > 0 {
                format!("USB 网络共享 · 已切换 {} 次", state.switches)
            } else {
                "已连接 · USB 网络共享".into()
            }
        } else if let Some(name) = state.model.as_deref() {
            format!("{} · {name}", status.text())
        } else if state.online {
            status.text().into()
        } else if state.waiting {
            "正在配对".into()
        } else if state.paired {
            "等待手机重连".into()
        } else {
            "尚未配对".into()
        };
        data.hIcon = self.icons[status as usize];
        fill(&mut data.szTip, &format!("ClipNear · {info}"));
        let ok = unsafe { Shell_NotifyIconW(if add { NIM_ADD } else { NIM_MODIFY }, &data) != 0 };
        if unsafe { IsWindowVisible(self.h) } == 0 {
            return ok;
        }
        let mut qr = None;
        let mut address = String::new();
        if !state.online && state.code.is_none() {
            let ips = addresses();
            if state.waiting {
                qr = self
                    .link
                    .invitation(&ips.join(","))
                    .and_then(|v| QrCode::encode_text(&v, QrCodeEcc::Medium).ok());
            }
            address = ips.join("   ");
            if address.is_empty() {
                address = "请先连接局域网".into()
            }
        }
        let has_qr = qr.is_some();
        QR.set(qr);
        let sharing = self.link.sharing();
        let (side, tip) = if state.code.is_some() {
            ("两端确认", "逐组核对全部字符。\n若不一致，请拒绝本次配对。")
        } else if state.confirming {
            ("等待手机确认", "请在手机上完成确认。\n取消后可以重新扫码。")
        } else if state.paired {
            (
                if state.once {
                    "仅一次授权"
                } else if state.persistent {
                    "已长期授权"
                } else if sharing {
                    "已临时授权"
                } else {
                    "手机读取已关闭"
                },
                if state.once {
                    "下一次请求即失效，含失败。"
                } else if state.persistent {
                    if state.images {
                        "文字和图片，重启仍有效。"
                    } else {
                        "旧授权仅限文字，重开可含图片。"
                    }
                } else if sharing {
                    "文字和图片，退出程序即关闭。"
                } else {
                    "允许手机按需取文字或图片。"
                },
            )
        } else {
            (
                "扫码配对",
                "点击「开始配对」显示二维码。\n也可以在手机上输入左侧地址。",
            )
        };
        unsafe {
            let img = GetDlgItem(self.h, 117);
            ShowWindow(img, if has_qr { SW_SHOW } else { SW_HIDE });
            InvalidateRect(img, null(), 0);
            for id in [118, 119] {
                ShowWindow(
                    GetDlgItem(self.h, id),
                    if has_qr { SW_HIDE } else { SW_SHOW },
                );
            }
            ShowWindow(
                GetDlgItem(self.h, 132),
                if state.paired && !sharing {
                    SW_SHOW
                } else {
                    SW_HIDE
                },
            );
            ShowWindow(
                GetDlgItem(self.h, 127),
                if state.paired && !sharing {
                    SW_SHOW
                } else {
                    SW_HIDE
                },
            );
            ShowWindow(
                GetDlgItem(self.h, 120),
                if state.paired { SW_SHOW } else { SW_HIDE },
            );
        }
        let model = state
            .model
            .map(|m| format!("已连接  ·  {m}"))
            .unwrap_or_else(|| "手机已连接".into());
        let (title, help, code, primary, secondary) = if let Some(c) = state.code {
            (
                "核对手机上的配对码",
                "请逐组核对。只有两端完全一致时才允许配对。",
                format!("{}    {}    {}", &c[..4], &c[4..8], &c[8..]),
                "一致，允许配对",
                "拒绝",
            )
        } else if state.online {
            (
                if state.checking {
                    "正在验证连接"
                } else {
                    if state.usb_sleep {
                        "USB · 手机熄屏"
                    } else {
                        model.as_str()
                    }
                },
                if state.checking {
                    "正在等待手机回应。检测不会读取剪贴板。"
                } else {
                    if state.usb_sleep {
                        "已暂停定时心跳。手机亮屏后将验证原连接。"
                    } else {
                        "手机复制单行文字或图片，或在手机端选图。选中电脑输入框，按下并松开快捷键。"
                    }
                },
                if self.hotkey.id == 0 {
                    "请在下方重新设置快捷键".into()
                } else {
                    self.hotkey.label()
                },
                "收起到托盘",
                "解除配对",
            )
        } else if state.paired {
            (
                if state.timed_out {
                    "手机响应超时"
                } else {
                    "等待手机自动重连"
                },
                if state.timed_out {
                    "已释放无响应连接。请检查手机网络与后台运行权限，解锁后可点「立即重试」。"
                } else {
                    "请确认两端在同一局域网。打开手机端，检查远程粘贴是否启用，或点「立即重试」。"
                },
                address,
                "收起到托盘",
                "解除配对",
            )
        } else if state.confirming {
            (
                "正在完成配对",
                "请保持手机和电脑在线。未收到手机确认前，可以取消此次配对。",
                String::new(),
                "取消配对",
                "退出",
            )
        } else if state.waiting {
            (
                "等待配对 · 两分钟内有效",
                "在手机端扫码或输入下方地址，再在两端核对配对码。",
                address,
                "取消等待",
                "退出",
            )
        } else {
            (
                "连接你的手机",
                "让手机和电脑连接同一局域网。配对时请保持此窗口打开。",
                address,
                "开始配对",
                "退出",
            )
        };
        for (id, text) in [
            (126, info.as_str()),
            (118, side),
            (119, tip),
            (
                120,
                if sharing {
                    "关闭授权"
                } else {
                    "允许到程序退出"
                },
            ),
            (111, title),
            (112, help),
            (113, &code),
            (114, primary),
            (115, secondary),
        ] {
            unsafe {
                SetDlgItemTextW(self.h, id, wide(text).as_ptr());
            }
        }
        ok
    }
    fn hide(&self) {
        self.link.arm(false);
        unsafe {
            KillTimer(self.h, 1);
            ShowWindow(self.h, SW_HIDE);
        }
    }
    fn show(&self) {
        unsafe {
            ShowWindow(self.h, SW_RESTORE);
            SetForegroundWindow(self.h);
        }
        if !self.link.view().usb_sleep {
            self.link.probe();
        }
        self.refresh(false);
    }
    fn menu(&self) -> i32 {
        unsafe {
            let menu = CreatePopupMenu();
            AppendMenuW(menu, 0, 1, w!("打开 ClipNear Rust"));
            AppendMenuW(
                menu,
                if at_login() { MF_CHECKED } else { 0 },
                2,
                w!("登录 Windows 后自动启动"),
            );
            if self.link.view().paired {
                AppendMenuW(
                    menu,
                    if self.link.sharing() { MF_CHECKED } else { 0 },
                    4,
                    if self.link.sharing() {
                        w!("关闭手机读取授权")
                    } else {
                        w!("允许到程序退出")
                    },
                );
            }
            AppendMenuW(menu, 0, 3, w!("退出"));
            let mut pt = POINT::default();
            GetCursorPos(&mut pt);
            SetForegroundWindow(self.h);
            let id = TrackPopupMenu(
                menu,
                TPM_RETURNCMD | TPM_RIGHTBUTTON,
                pt.x,
                pt.y,
                0,
                self.h,
                null(),
            );
            DestroyMenu(menu);
            PostMessageW(self.h, WM_NULL, 0, 0);
            id
        }
    }
}

pub fn run(
    dir: PathBuf,
    addr: Ipv4Addr,
    port: u16,
    tray: bool,
    ready: impl FnOnce(Arc<Link>),
) -> io::Result<()> {
    unsafe {
        use windows_sys::Win32::UI::HiDpi::*;
        SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_SYSTEM_AWARE);
        let instance = GetModuleHandleW(null());
        let h = CreateDialogParamW(instance, 101usize as _, null_mut(), Some(dialog), 0);
        if h.is_null() {
            return Err(io::Error::last_os_error());
        }
        let handle = h as usize;
        let link = Link::start(dir.clone(), addr, port, move || {
            PostMessageW(handle as HWND, CHANGE, 0, 0);
        })?;
        let ico = LoadIconW(instance, 1usize as _);
        let font = title_font(h);
        let icons = [
            Status::Waiting,
            Status::Checking,
            Status::Online,
            Status::Error,
            Status::Standby,
        ]
        .map(|s| {
            let icon = s.icon();
            if icon.is_null() {
                ico
            } else {
                icon
            }
        });
        let mut panel = Panel {
            h,
            link: link.clone(),
            icons,
            hotkey: hotkey::Hotkey::new(h, &dir, addr.is_loopback()),
        };
        SendMessageW(h, WM_SETICON, ICON_SMALL as usize, ico as isize);
        TASKBAR.get_or_init(|| RegisterWindowMessageW(w!("TaskbarCreated")));
        // Explorer may not have created the notification area at login.
        let mut retries = 0;
        if !panel.refresh(true) {
            SetTimer(h, 2, 1000, None);
        }
        let mut change = null_mut();
        // Loopback tests inject probes explicitly. Host interface changes are unrelated.
        if !addr.is_loopback() {
            NotifyUnicastIpAddressChange(AF_INET, Some(network), h, false, &mut change);
        }
        if panel.hotkey.id == 0 {
            let msg = format!(
                "{} 被占用或不可用。请在面板更换组合或重新点「应用」。",
                panel.hotkey.label()
            );
            SetDlgItemTextW(h, 116, wide(&msg).as_ptr());
            notice(h, &msg);
        }
        if !tray || (!addr.is_loopback() && !link.view().paired) {
            panel.show()
        }
        ready(link.clone());
        let (tx, rx) = mpsc::channel();
        let mut target: Option<Target> = None;
        let mut pending_text = None;
        enum UpdateResult {
            Check(Result<update::Release, &'static str>),
            File(&'static str),
        }
        let (updates, results) = mpsc::channel();
        let mut updating = false;
        let mut digest: Option<String> = None;
        let mut manual_check = false;
        let mut diagnosis = false;
        let mut m = MSG::default();
        while GetMessageW(&mut m, null_mut(), 0, 0) > 0 {
            match m.message {
                UPDATED => {
                    if let Ok(result) = results.try_recv() {
                        updating = false;
                        SetDlgItemTextW(h, 129, w!("检查更新"));
                        SetDlgItemTextW(h, 130, w!("校验文件"));
                        match result {
                            UpdateResult::Check(Ok(release)) => {
                                digest = Some(release.digest.clone());
                                update::show(h, &release);
                            }
                            UpdateResult::File(msg) | UpdateResult::Check(Err(msg)) => {
                                MessageBoxW(h, wide(msg).as_ptr(), w!("ClipNear · 更新"), MB_OK);
                            }
                        }
                    }
                }
                OPEN => panel.show(),
                TRAY | TRAY_ACTION => match m.lParam as u32 {
                    WM_LBUTTONUP | WM_LBUTTONDBLCLK => panel.show(),
                    WM_RBUTTONUP => match panel.menu() {
                        1 => panel.show(),
                        2 => {
                            if !toggle_login() {
                                notice(h, "更改自启动失败")
                            }
                        }
                        3 => break,
                        4 => {
                            PostMessageW(h, ACTION, 120, 0);
                        }
                        _ => {}
                    },
                    _ => {}
                },
                PROBE => {
                    if !link.view().usb_sleep {
                        link.probe();
                    }
                    panel.refresh(false);
                }
                CHANGE => {
                    if manual_check {
                        let status = link.view();
                        if !status.checking {
                            manual_check = false;
                            let msg = if status.usb_sleep {
                                "手机已回应，仍在熄屏待机。请先解锁手机。"
                            } else if status.online {
                                "手机响应正常。仅验证当前连接，未读取剪贴板。"
                            } else {
                                "连接已中断，请检查手机网络和后台运行权限。"
                            };
                            SetDlgItemTextW(h, 116, wide(msg).as_ptr());
                        }
                    } else if diagnosis {
                        diagnosis = false;
                        SetDlgItemTextW(
                            h,
                            116,
                            w!("只在主动请求时读取文字或图片。关闭窗口可收起到托盘。"),
                        );
                    }
                    panel.refresh(false);
                }
                WM_TIMER if m.hwnd == h && m.wParam == 1 => {
                    KillTimer(h, 1);
                    link.arm(false);
                    panel.refresh(false);
                }
                ACTION => {
                    let st = link.view();
                    match m.wParam {
                        123 | 124 => {
                            manual_check = false;
                            diagnosis = false;
                            let msg = panel.hotkey.apply(m.wParam == 124);
                            SetDlgItemTextW(h, 116, wide(&msg).as_ptr());
                        }
                        125 => {
                            diagnosis = true;
                            let msg = if target.is_some() {
                                "正在传输，请稍后再检测。"
                            } else if st.online {
                                manual_check = true;
                                link.probe();
                                "正在检查手机响应，检测期间不会读取剪贴板。"
                            } else if !st.paired {
                                "请先点击「开始配对」，并在两端核对配对码。"
                            } else if addresses().is_empty() {
                                "未找到局域网 IPv4 地址。请检查 Wi-Fi 或网线。"
                            } else {
                                "未收到手机连接。请检查同一局域网、手机后台权限和 TCP 43782 防火墙设置。"
                            };
                            SetDlgItemTextW(h, 116, wide(msg).as_ptr());
                        }
                        129 | 130 if !updating && !addr.is_loopback() => {
                            let tx = updates.clone();
                            if m.wParam == 129 {
                                digest = None;
                                updating = true;
                                SetDlgItemTextW(h, 129, w!("检查中…"));
                                std::thread::spawn(move || {
                                    let _ = tx.send(UpdateResult::Check(update::check()));
                                    PostMessageW(handle as HWND, UPDATED, 0, 0);
                                });
                            } else if let Some(expected) = digest.clone() {
                                if let Some(path) = update::choose(h) {
                                    updating = true;
                                    SetDlgItemTextW(h, 130, w!("校验中…"));
                                    std::thread::spawn(move || {
                                        let _ = tx.send(UpdateResult::File(update::verify(
                                            path, expected,
                                        )));
                                        PostMessageW(handle as HWND, UPDATED, 0, 0);
                                    });
                                }
                            } else {
                                MessageBoxW(
                                    h,
                                    w!("请先检查更新，获取对应版本的校验值。"),
                                    w!("ClipNear"),
                                    MB_OK,
                                );
                            }
                        }
                        128 => {
                            MessageBoxW(
                                h,
                                wide(&link.diagnostics()).as_ptr(),
                                w!("ClipNear · 本地诊断"),
                                MB_OK,
                            );
                        }
                        120 | 127 | 132 if st.paired => {
                            let allow = !link.sharing();
                            let always = m.wParam == 127;
                            if m.wParam != 120 && !allow {
                                continue;
                            }
                            let prompt = if m.wParam == 132 {
                                w!("仅允许下一次请求读取电脑文字或图片？请求失败也会消耗授权。")
                            } else if always {
                                w!("始终允许这台配对手机在电脑解锁时读取文字或图片？重启后仍有效，可能包含密码等隐私内容。可在面板随时关闭。")
                            } else {
                                w!("直到程序退出，允许配对手机在电脑解锁时读取文字或图片？可能包含密码等隐私内容。")
                            };
                            if (!allow
                                || MessageBoxW(
                                    h,
                                    prompt,
                                    w!("ClipNear · 允许手机读取"),
                                    MB_YESNO | MB_DEFBUTTON2 | MB_ICONWARNING,
                                ) == IDYES)
                                && link.authorize(allow, always, m.wParam == 132).is_err()
                            {
                                MessageBoxW(
                                    h,
                                    w!("无法更改授权。请检查用户目录是否可写。原授权仍有效。"),
                                    w!("ClipNear"),
                                    MB_ICONERROR,
                                );
                            }
                        }
                        2 => panel.hide(),
                        114 if st.code.is_some() => {
                            // A queued click on “Cancel” cannot approve a newly arrived request.
                            let mut caption = [0; 32];
                            let n = GetDlgItemTextW(h, 114, caption.as_mut_ptr(), 32);
                            link.answer(
                                IsWindowVisible(h) != 0
                                    && caption[..n as usize]
                                        .iter()
                                        .copied()
                                        .eq("一致，允许配对".encode_utf16()),
                            );
                        }
                        115 if st.code.is_some() => link.answer(false),
                        114 if st.paired => panel.hide(),
                        114 => {
                            if st.waiting {
                                KillTimer(h, 1)
                            } else {
                                SetTimer(h, 1, 120000, None) as i32
                            };
                            link.arm(!st.waiting);
                        }
                        115 if st.paired => {
                            if MessageBoxW(
                                h,
                                w!("解除后两个 Windows 版本都需要重新配对。确定断开吗？"),
                                w!("ClipNear"),
                                MB_YESNO | MB_DEFBUTTON2 | MB_ICONQUESTION,
                            ) == IDYES
                                && link.forget().is_err()
                            {
                                notice(h, "解除配对失败")
                            }
                        }
                        115 => break,
                        _ => {}
                    }
                    panel.refresh(false);
                }
                WM_HOTKEY
                    if panel.hotkey.id != 0
                        && m.wParam == panel.hotkey.id as usize
                        && !addr.is_loopback()
                        && target.is_none() =>
                {
                    let Some(windows) = focus().filter(|(a, _)| *a != h) else {
                        notice(h, "请先选中其他应用的输入框");
                        continue;
                    };
                    let out = tx.clone();
                    let when = Instant::now();
                    if let Some(peer) = link.request(move |answer| {
                        let _ = out.send(answer);
                        PostMessageW(handle as HWND, REPLY, 0, 0);
                    }) {
                        target = Some(Target {
                            key: panel.hotkey.key(),
                            peer,
                            windows,
                            when,
                        });
                    } else {
                        notice(h, "手机未连接，请检查两端状态")
                    }
                }
                REPLY | WM_TIMER if m.message == REPLY || (m.hwnd == h && m.wParam == 3) => {
                    if m.message == REPLY {
                        match rx.try_recv() {
                            Ok(Ok(value)) => pending_text = Some(value),
                            Ok(Err(reason)) => {
                                target = None;
                                notice(h, reason);
                                continue;
                            }
                            Err(_) => continue,
                        }
                    }
                    let Some(t) = target.as_ref() else { continue };
                    // Keep the message pump responsive while the user releases Ctrl/Alt/V.
                    if pending_text.is_some() && t.waiting() && SetTimer(h, 3, 25, None) != 0 {
                        continue;
                    }
                    KillTimer(h, 3);
                    if let Some(value) = pending_text.take() {
                        let ok = match value {
                            link::Received::Text(text) => link.is_current(&t.peer) && t.send(&text),
                            link::Received::Image(image) => t.paste_image(h, &link, &image),
                        };
                        if !ok {
                            notice(h, "已取消输入，请保持连接和输入焦点不变并松开快捷键");
                        } else {
                            link.pasted(&t.peer);
                        }
                        target = None;
                    }
                }
                RESTORE | WM_TIMER if m.message == RESTORE || (m.hwnd == h && m.wParam == 2) => {
                    KillTimer(h, 2);
                    if panel.refresh(true) || panel.refresh(false) {
                        retries = 0;
                    } else if retries < 30 {
                        retries += 1;
                        SetTimer(h, 2, 1000, None);
                    } else {
                        panel.show();
                        SetDlgItemTextW(h, 116, w!("托盘暂不可用，请检查 Windows 资源管理器。"));
                    }
                }
                _ => {
                    if IsDialogMessageW(h, &m) == 0 {
                        TranslateMessage(&m);
                        DispatchMessageW(&m);
                    }
                }
            }
        }
        link.arm(false);
        if !change.is_null() {
            CancelMibChangeNotify2(change);
        }
        if panel.hotkey.id != 0 {
            UnregisterHotKey(h, panel.hotkey.id);
        }
        Shell_NotifyIconW(NIM_DELETE, &icon(h));
        DestroyWindow(h);
        for icon in icons {
            if icon != ico {
                DestroyIcon(icon);
            }
        }
        if !font.is_null() {
            DeleteObject(font);
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn unicode_events() {
        let text = "测试 🍏";
        let e = super::inputs(text);
        assert_eq!(e.len(), 10);
        for (pair, unit) in e.chunks(2).zip(text.encode_utf16()) {
            unsafe {
                assert_eq!(pair[0].Anonymous.ki.wScan, unit);
                assert_eq!(pair[0].Anonymous.ki.dwFlags, 4);
                assert_eq!(pair[1].Anonymous.ki.dwFlags, 6);
            }
        }
    }
}
