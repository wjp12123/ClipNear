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
pub const TITLE: *const u16 = w!("ClipNear  ·  Rust 0.2.0-dev");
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

fn addresses() -> String {
    let mut size = 0;
    unsafe {
        GetIpAddrTable(null_mut(), &mut size, 0);
        if size < 4 {
            return String::new();
        }
        let mut buf = vec![0u32; (size as usize).div_ceil(4)];
        if GetIpAddrTable(buf.as_mut_ptr().cast(), &mut size, 0) != 0 {
            return String::new();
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
        ips.iter()
            .take(3)
            .map(|(rank, a)| {
                if *rank == 0 {
                    format!("Wi-Fi  {a}")
                } else {
                    a.to_string()
                }
            })
            .collect::<Vec<_>>()
            .join("   ")
    }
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
fn keys_up() -> bool {
    [16, 17, 18, 91, 92, 86]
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
    peer: Arc<link::Peer>,
    windows: (HWND, HWND),
    when: Instant,
}
impl Target {
    fn waiting(&self) -> bool {
        self.when.elapsed() < Duration::from_millis(2200)
            && focus() == Some(self.windows)
            && !keys_up()
    }
    fn send(&self, value: &str) -> bool {
        if !link::valid(value) || focus() != Some(self.windows) || !keys_up() {
            return false;
        }
        let events = inputs(value);
        let n = events.len() as u32;
        self.when.elapsed() <= Duration::from_secs(4)
            && keys_up()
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
        TRAY => {
            PostMessageW(h, TRAY_ACTION, wp, _lp);
            1
        }
        x if x != 0 && TASKBAR.get() == Some(&x) => {
            PostMessageW(h, RESTORE, 0, 0);
            1
        }
        WM_COMMAND => {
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
struct Panel {
    h: HWND,
    link: Arc<Link>,
    ico: HICON,
}
impl Panel {
    fn refresh(&self, add: bool) -> bool {
        let state = self.link.view();
        let mut data = icon(self.h);
        data.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP;
        data.uCallbackMessage = TRAY;
        data.hIcon = self.ico;
        fill(
            &mut data.szTip,
            if state.online {
                "ClipNear Rust · 已连接"
            } else {
                "ClipNear Rust · 等待连接"
            },
        );
        let ok = unsafe { Shell_NotifyIconW(if add { NIM_ADD } else { NIM_MODIFY }, &data) != 0 };
        if unsafe { IsWindowVisible(self.h) } == 0 {
            return ok;
        }
        let mut address = String::new();
        if !state.online && state.code.is_none() {
            address = addresses();
            if address.is_empty() {
                address = "请先连接局域网".into()
            }
        }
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
                "手机已连接",
                "在已解锁的手机上复制单行文字，然后在电脑输入框按下并松开快捷键。",
                "Ctrl   +   Alt   +   V".into(),
                "收起到托盘",
                "解除配对",
            )
        } else if state.paired {
            (
                "等待手机自动重连",
                "请确认两端在同一局域网。打开手机端，检查远程粘贴是否启用，或点「立即重试」。",
                address,
                "收起到托盘",
                "解除配对",
            )
        } else if state.waiting {
            (
                "等待配对 · 两分钟内有效",
                "在手机上输入下方局域网地址，点击「发起配对」。",
                address,
                "取消等待",
                "退出",
            )
        } else {
            (
                "连接你的手机",
                "让两端连接同一 Wi-Fi，点击「开始配对」，再在手机上输入下方电脑地址。",
                address,
                "开始配对",
                "退出",
            )
        };
        for (id, text) in [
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
        self.link.probe();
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
                    w!("本次运行允许手机取电脑文字"),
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
        let instance = GetModuleHandleW(null());
        let h = CreateDialogParamW(instance, 101usize as _, null_mut(), Some(dialog), 0);
        if h.is_null() {
            return Err(io::Error::last_os_error());
        }
        let handle = h as usize;
        let link = Link::start(dir, addr, port, move || {
            PostMessageW(handle as HWND, CHANGE, 0, 0);
        })?;
        let ico = LoadIconW(instance, 1usize as _);
        let panel = Panel {
            h,
            link: link.clone(),
            ico,
        };
        SendMessageW(h, WM_SETICON, ICON_SMALL as usize, ico as isize);
        TASKBAR.get_or_init(|| RegisterWindowMessageW(w!("TaskbarCreated")));
        // Explorer may not have created the notification area at login.
        let mut retries = 0;
        if !panel.refresh(true) {
            SetTimer(h, 2, 1000, None);
        }
        let mut change = null_mut();
        NotifyUnicastIpAddressChange(AF_INET, Some(network), h, false, &mut change);
        let hotkey = RegisterHotKey(
            h,
            1,
            MOD_NOREPEAT | MOD_ALT | MOD_CONTROL,
            if addr.is_loopback() { 0x87 } else { 0x56 },
        ) != 0;
        if !hotkey {
            SetDlgItemTextW(h, 116, w!("快捷键被占用，请释放后重启 ClipNear。"));
            notice(h, "快捷键被占用，请释放后重启 ClipNear。");
        }
        if !tray || (!addr.is_loopback() && !link.view().paired) {
            panel.show()
        }
        ready(link.clone());
        let (tx, rx) = mpsc::channel();
        let mut target: Option<Target> = None;
        let mut pending_text = None;
        let mut m = MSG::default();
        while GetMessageW(&mut m, null_mut(), 0, 0) > 0 {
            match m.message {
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
                            if link.sharing() {
                                link.set_sharing(false);
                            } else if MessageBoxW(h,w!("允许已配对手机在电脑解锁时请求当前剪贴板文字？可能包含密码等隐私内容。仅在本次运行有效，可随时从托盘关闭。"),w!("ClipNear · 允许手机取文"),MB_YESNO|MB_DEFBUTTON2|MB_ICONWARNING)==IDYES {
                                link.set_sharing(true);
                            }
                        }
                        _ => {}
                    },
                    _ => {}
                },
                PROBE => {
                    link.probe();
                    panel.refresh(false);
                }
                CHANGE => {
                    panel.refresh(false);
                }
                WM_TIMER if m.wParam == 1 => {
                    KillTimer(h, 1);
                    link.arm(false);
                    panel.refresh(false);
                }
                ACTION => {
                    let st = link.view();
                    match m.wParam {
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
                WM_HOTKEY if m.wParam == 1 && hotkey && !addr.is_loopback() && target.is_none() => {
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
                            peer,
                            windows,
                            when,
                        });
                    } else {
                        notice(h, "手机未连接，请检查两端状态")
                    }
                }
                REPLY | WM_TIMER if m.message == REPLY || m.wParam == 3 => {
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
                        if !link.is_current(&t.peer) || !t.send(&value) {
                            notice(h, "已取消输入，请保持连接和输入焦点不变并松开快捷键");
                        }
                        target = None;
                    }
                }
                RESTORE | WM_TIMER if m.message == RESTORE || m.wParam == 2 => {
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
        if hotkey {
            UnregisterHotKey(h, 1);
        }
        Shell_NotifyIconW(NIM_DELETE, &icon(h));
        DestroyWindow(h);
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
