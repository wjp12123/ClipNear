use crate::identity::{certificate, hash, load, random, save};
use rustls::{ServerConfig, ServerConnection, StreamOwned};
use std::{
    fs,
    io::{self, Read, Write},
    net::{IpAddr, Ipv4Addr, Shutdown, TcpListener, TcpStream, UdpSocket},
    os::windows::io::{AsRawHandle, AsRawSocket, FromRawHandle, OwnedHandle},
    path::PathBuf,
    sync::{
        atomic::{AtomicUsize, Ordering},
        mpsc, Arc, Mutex,
    },
    thread,
    time::{Duration, Instant},
};
use subtle::ConstantTimeEq;
use windows_sys::Win32::{
    Foundation::WAIT_TIMEOUT,
    Networking::WinSock::{WSAEventSelect, FD_CLOSE, FD_READ},
    System::Threading::{CreateEventW, SetEvent, WaitForMultipleObjects},
};
use zeroize::Zeroizing;
pub const BUILD: u32 = 17;
const APK: &[u8] = include_bytes!(concat!(env!("OUT_DIR"), "/ClipNear.apk"));
type Tls = StreamOwned<ServerConnection, TcpStream>;
pub enum Content {
    Text(String),
    Image(Vec<u8>),
}
pub enum Received {
    Text(String),
    Image(crate::picture::Picture),
}
pub type Reply = Result<Received, &'static str>;
type Callback = Box<dyn FnOnce(Reply) + Send>;
const IO_TIMEOUT: Duration = Duration::from_secs(8);
pub fn local(ip: IpAddr) -> bool {
    matches!(ip,IpAddr::V4(a) if a.is_private()||a.is_link_local()||a.is_loopback())
}
pub fn valid(s: &str) -> bool {
    !s.is_empty()
        && s.len() <= 16384
        && !s
            .chars()
            .any(|c| c.is_control() || matches!(c, '\u{2028}' | '\u{2029}'))
}
fn device_name(name: &str) -> bool {
    !name.trim().is_empty()
        && name.len() <= 80
        && name
            .chars()
            .all(|c| c.is_alphanumeric() || " ._-()+".contains(c))
}
fn error() -> io::Error {
    io::Error::other("connection closed")
}
fn read<const N: usize>(s: &mut impl Read) -> io::Result<[u8; N]> {
    let mut bytes = [0; N];
    s.read_exact(&mut bytes)?;
    Ok(bytes)
}
fn reply(s: &mut impl Read) -> io::Result<Reply> {
    Ok(match read::<1>(s)?[0] {
        1 => {
            let size = u16::from_be_bytes(read(s)?) as usize;
            if !(1..=16384).contains(&size) {
                return Err(error());
            }
            let mut data = vec![0; size];
            s.read_exact(&mut data)?;
            let value = String::from_utf8(data).map_err(|_| error())?;
            if valid(&value) {
                Ok(Received::Text(value))
            } else {
                Err("仅支持单行文字")
            }
        }
        11 => {
            let size = u32::from_be_bytes(read(s)?) as usize;
            if !(1..=crate::picture::MAX).contains(&size) {
                return Err(error());
            }
            let mut data = vec![0; size];
            let started = Instant::now();
            let mut received = 0;
            while received < size {
                let n = s.read(&mut data[received..])?;
                if n == 0 || started.elapsed() > Duration::from_secs(30) {
                    return Err(error());
                }
                received += n;
            }
            crate::picture::decode(data)
                .map(Received::Image)
                .map_err(|_| "图片损坏或分辨率过大")
        }
        9 => Err("仅支持可读取的 PNG 或 JPEG 单图"),
        10 => Err("图片超过 20 MiB 或 2400 万像素"),
        2 => Err("请先解锁手机"),
        3 => Err("剪贴板为空、无权读取或格式不支持"),
        4 => Err("请检查悬浮窗权限"),
        5 => Err("已阻止传输敏感内容"),
        6 => Err("文本超过 16 KiB"),
        7 => Err("仅支持单行文字"),
        _ => return Err(error()),
    })
}
fn event() -> io::Result<OwnedHandle> {
    unsafe {
        let h = CreateEventW(std::ptr::null(), 0, 0, std::ptr::null());
        if h.is_null() {
            return Err(io::Error::last_os_error());
        }
        Ok(OwnedHandle::from_raw_handle(h))
    }
}
pub struct Peer {
    socket: TcpStream,
    wake: OwnedHandle,
}
// Block on socket closure or a UI request. Disable event selection before
// restoring blocking I/O for TLS, so idle connections require no polling.
impl Peer {
    fn signal(&self) {
        unsafe {
            SetEvent(self.wake.as_raw_handle());
        }
    }
    fn wait(&self, network: &OwnedHandle, interval: u32) -> io::Result<bool> {
        let fd = self.socket.as_raw_socket() as usize;
        let events = [network.as_raw_handle(), self.wake.as_raw_handle()];
        unsafe {
            if WSAEventSelect(fd, events[0] as isize, (FD_READ | FD_CLOSE) as i32) != 0 {
                return Err(error());
            }
            let which = WaitForMultipleObjects(2, events.as_ptr(), 0, interval);
            if WSAEventSelect(fd, 0, 0) != 0 {
                return Err(error());
            }
            self.socket.set_nonblocking(false)?;
            match which {
                1 => Ok(true),
                WAIT_TIMEOUT => Ok(false),
                _ => Err(error()),
            }
        }
    }
}
// Older phones only recognise grant bytes 10..12.
fn detailed_grants(version: &str) -> bool {
    let (base, tag) = version.split_once('-').unwrap_or((version, ""));
    let mut parts = base.split('.').map(str::parse::<u32>);
    match (parts.next(), parts.next(), parts.next(), parts.next()) {
        (Some(Ok(a)), Some(Ok(b)), Some(Ok(c)), None) => {
            (a, b, c) > (0, 4, 0)
                || ((a, b, c) == (0, 4, 0)
                    && (tag.is_empty()
                        || tag
                            .strip_prefix("test")
                            .and_then(|v| v.parse::<u32>().ok())
                            .is_some_and(|n| n >= 2)))
        }
        _ => false,
    }
}
struct Handoff {
    source: IpAddr,
    checked: Instant,
    previous: Option<&'static str>,
}
#[derive(Default)]
struct State {
    phone: Option<[u8; 32]>,
    share: bool,
    once: bool,
    images: bool,
    last_response: Option<Instant>,
    usb: bool,
    handoff: Option<Handoff>,
    switches: u32,
    persistent: bool,
    version: Option<String>,
    since: Option<Instant>,
    reconnects: u32,
    last_issue: Option<&'static str>,
    last_transfer: Option<(Instant, &'static str)>,
    grant: u64,
    invite: Option<[u8; 16]>,
    model: Option<String>,
    until: Option<Instant>,
    approval: Option<(String, mpsc::Sender<bool>)>,
    pairing: Option<TcpStream>,
    peer: Option<Arc<Peer>>,
    pending: Option<(Instant, Callback)>,
    checking: bool,
    usb_sleep: bool,
    timed_out: bool,
}
impl State {
    fn cancel_pairing(&mut self) {
        self.until = None;
        self.invite = None;
        self.approval = None;
        if let Some(socket) = self.pairing.take() {
            let _ = socket.shutdown(Shutdown::Both);
        }
    }
    fn permission(&self) -> u8 {
        if self.share && self.version.as_deref().is_some_and(detailed_grants) {
            if self.once {
                return 13;
            }
            if !self.images {
                return 14;
            }
            if !self.persistent {
                return 15;
            }
        }
        if self.persistent {
            12
        } else if self.share {
            11
        } else {
            10
        }
    }
    fn stop(&mut self) {
        self.since = None;
        self.version = None;
        self.model = None;
        if let Some(p) = self.peer.take() {
            let _ = p.socket.shutdown(Shutdown::Both);
            p.signal();
        }
        self.checking = false;
        self.usb_sleep = false;
        self.usb = false;
        self.timed_out = false;
        if let Some((_, done)) = self.pending.take() {
            done(Err("连接已中断，请重试"))
        }
    }
    fn current(&self, p: &Arc<Peer>) -> bool {
        self.peer
            .as_ref()
            .is_some_and(|active| Arc::ptr_eq(active, p))
    }
}
pub struct View {
    pub online: bool,
    pub switches: u32,
    pub once: bool,
    pub images: bool,
    pub persistent: bool,
    pub checking: bool,
    pub usb_sleep: bool,
    pub usb: bool,
    pub timed_out: bool,
    pub paired: bool,
    pub waiting: bool,
    pub confirming: bool,
    pub code: Option<String>,
    pub model: Option<String>,
}
pub struct Link {
    dir: PathBuf,
    cert: Vec<u8>,
    config: Arc<ServerConfig>,
    state: Mutex<State>,
    changed: Box<dyn Fn() + Send + Sync>,
    slots: AtomicUsize,
}
impl Link {
    pub fn start(
        dir: PathBuf,
        address: Ipv4Addr,
        port: u16,
        changed: impl Fn() + Send + Sync + 'static,
    ) -> io::Result<Arc<Self>> {
        let listener = TcpListener::bind((address, port))?;
        fs::create_dir_all(&dir)?;
        let (cert, config) = certificate(&dir)?;
        let file = dir.join("phone.bin");
        let phone = if file.try_exists()? {
            Some(load(&file)?.try_into().map_err(|_| error())?)
        } else {
            None
        };
        // Bind permission to this pairing. A missing or unreadable grant defaults to off.
        let saved = phone.and_then(|id: [u8; 32]| {
            let data = load(&dir.join("allow.bin")).ok()?;
            if data.strip_prefix(b"ClipNear/allow/2/") == Some(&id[..]) {
                Some(true)
            } else if data.strip_prefix(b"ClipNear/allow/1/") == Some(&id[..]) {
                Some(false)
            } else {
                None
            }
        });
        let persistent = saved.is_some();
        let link = Arc::new(Self {
            dir,
            cert,
            config: Arc::new(config),
            state: Mutex::new(State {
                phone,
                share: persistent,
                images: saved == Some(true),
                persistent,
                ..Default::default()
            }),
            changed: Box::new(changed),
            slots: AtomicUsize::new(0),
        });
        // TCP stays available even if discovery is temporarily unable to bind.
        let server = link.clone();
        thread::spawn(move || {
            let mut buf = [0; 128];
            loop {
                if let Ok(udp) = UdpSocket::bind((address, port)) {
                    while let Ok((n, from)) = udp.recv_from(&mut buf) {
                        if &buf[..n] == b"ClipNear/1?" && local(from.ip()) && server.view().paired {
                            let _ = udp.send_to(b"ClipNear/1!", from);
                        }
                    }
                }
                thread::sleep(Duration::from_secs(2));
            }
        });
        let server = link.clone();
        thread::spawn(move || {
            for socket in listener.incoming() {
                let Ok(socket) = socket else {
                    thread::sleep(Duration::from_millis(500));
                    continue;
                };
                if !socket.peer_addr().is_ok_and(|a| local(a.ip()))
                    || server.slots.load(Ordering::Relaxed) >= 4
                {
                    continue;
                }
                server.slots.fetch_add(1, Ordering::Relaxed);
                let worker = server.clone();
                if thread::Builder::new()
                    .spawn(move || {
                        let _ = worker.serve(socket);
                        worker.slots.fetch_sub(1, Ordering::Relaxed);
                    })
                    .is_err()
                {
                    server.slots.fetch_sub(1, Ordering::Relaxed);
                }
            }
        });
        Ok(link)
    }
    pub fn view(&self) -> View {
        let st = self.state.lock().unwrap();
        View {
            online: st.peer.is_some(),
            switches: st.switches,
            once: st.once,
            images: st.images,
            persistent: st.persistent,
            checking: st.checking,
            usb_sleep: st.usb_sleep,
            usb: st.usb,
            timed_out: st.timed_out,
            model: st.model.clone(),
            confirming: st.pairing.is_some(),
            paired: st.phone.is_some(),
            waiting: st.until.is_some_and(|t| t > Instant::now()),
            code: st.approval.as_ref().map(|(c, _)| c.clone()),
        }
    }
    pub fn invitation(&self, hosts: &str) -> Option<String> {
        let st = self.state.lock().unwrap();
        if hosts.is_empty() || st.pairing.is_some() || st.until? <= Instant::now() {
            return None;
        }
        let hex = |b: &[u8]| b.iter().map(|v| format!("{v:02x}")).collect::<String>();
        Some(format!(
            "CN2|{}|{}|{}",
            hosts,
            hex(&st.invite?),
            hex(&hash(&self.cert).ok()?)
        ))
    }
    pub fn arm(&self, on: bool) {
        let mut st = self.state.lock().unwrap();
        st.cancel_pairing();
        if on && st.phone.is_none() {
            st.invite = random().ok().map(|v| v[..16].try_into().unwrap());
            st.until = Some(Instant::now() + Duration::from_secs(120));
        }
    }
    pub fn answer(&self, ok: bool) {
        let mut st = self.state.lock().unwrap();
        if let Some((_, tx)) = st.approval.take() {
            let _ = tx.send(ok && st.until.is_some_and(|t| t > Instant::now()));
        }
        if !ok {
            st.cancel_pairing();
        }
    }
    pub fn forget(&self) -> io::Result<()> {
        let mut st = self.state.lock().unwrap();
        self.clear_permission()?;
        fs::remove_file(self.dir.join("phone.bin"))?;
        st.persistent = false;
        st.last_issue = None;
        st.handoff = None;
        st.switches = 0;
        st.last_response = None;
        st.last_transfer = None;
        st.reconnects = 0;
        st.phone = None;
        st.share = false;
        st.once = false;
        st.images = false;
        st.until = None;
        st.stop();
        drop(st);
        (self.changed)();
        Ok(())
    }
    pub fn sharing(&self) -> bool {
        self.state.lock().unwrap().share
    }
    fn clear_permission(&self) -> io::Result<()> {
        match fs::remove_file(self.dir.join("allow.bin")) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
            other => other,
        }
    }
    #[allow(dead_code)]
    pub fn set_sharing(&self, allow: bool, persistent: bool) -> io::Result<()> {
        self.authorize(allow, persistent, false)
    }
    pub fn authorize(&self, allow: bool, persistent: bool, once: bool) -> io::Result<()> {
        let mut st = self.state.lock().unwrap();
        let id = st.phone.ok_or_else(error)?;
        if allow && persistent {
            save(
                &self.dir.join("allow.bin"),
                &[&b"ClipNear/allow/2/"[..], &id[..]].concat(),
            )?;
        } else {
            self.clear_permission()?;
        }
        st.share = allow;
        st.once = allow && once;
        st.images = allow;
        st.persistent = allow && persistent;
        st.grant = st.grant.wrapping_add(1);
        if st.version.is_some() && !st.usb_sleep {
            if let Some(peer) = st.peer.as_ref() {
                peer.signal();
            }
        }
        Ok(())
    }
    pub fn diagnostics(&self) -> String {
        let st = self.state.lock().unwrap();
        let duration = st
            .since
            .map(|t| {
                format!(
                    "在线 {} 分 {} 秒",
                    t.elapsed().as_secs() / 60,
                    t.elapsed().as_secs() % 60
                )
            })
            .unwrap_or_else(|| "离线".into());
        let transfer = st
            .last_transfer
            .map(|(t, way)| format!("{} · {} 秒前", way, t.elapsed().as_secs()))
            .unwrap_or_else(|| "暂无".into());
        let package = if APK.is_empty() {
            "未内置"
        } else {
            env!("CARGO_PKG_VERSION")
        };
        let response = st
            .last_response
            .map(|t| format!("{} 秒前", t.elapsed().as_secs()))
            .unwrap_or_else(|| "暂无".into());
        let status = if st.checking {
            "检测中"
        } else if st.usb_sleep {
            "USB 熄屏待机"
        } else if st.usb {
            "USB 网络共享"
        } else if st.peer.is_some() {
            "已连接"
        } else {
            "等待手机"
        };
        let grant = match (st.share, st.once, st.persistent, st.images) {
            (false, ..) => "未授权",
            (_, true, ..) => "仅下一次请求",
            (_, _, _, false) => "旧授权 · 仅文字",
            (_, _, true, _) => "长期 · 文字和图片",
            _ => "退出前 · 文字和图片",
        };
        let switches = st.switches;
        format!("Windows {}  ·  Android {}\n手机读取  {grant}\n{status} · 最近回应 {response}\n手机更新包  {package}\n{}  ·  重连 {} 次 · 切换 USB {switches} 次\n最近传输  {}\n最近断线  {}\n\n仅统计本次运行，不保存文字。",env!("CARGO_PKG_VERSION"),st.version.as_deref().unwrap_or("未知"),duration,st.reconnects,transfer,st.last_issue.unwrap_or("暂无"))
    }
    pub fn pasted(&self, peer: &Arc<Peer>) {
        let mut st = self.state.lock().unwrap();
        if st.current(peer) {
            st.last_transfer = Some((Instant::now(), "手机 → 电脑"));
        }
    }
    fn send_desktop(
        &self,
        s: &mut Tls,
        peer: &Arc<Peer>,
        grant: u64,
        images: bool,
        once: bool,
    ) -> io::Result<()> {
        let started = Instant::now();
        let (header, bytes) = match crate::desktop::read(images) {
            Err(code) => return s.write_all(&[code]),
            Ok(Content::Text(value)) => {
                if value.is_empty() {
                    return s.write_all(&[3]);
                }
                if value.len() > 16384 {
                    return s.write_all(&[6]);
                }
                if !valid(&value) {
                    return s.write_all(&[7]);
                }
                (
                    vec![1, (value.len() >> 8) as u8, value.len() as u8],
                    Zeroizing::new(value.into_bytes()),
                )
            }
            Ok(Content::Image(data)) => {
                if !images || data.is_empty() || data.len() > crate::picture::MAX {
                    return s.write_all(&[10]);
                }
                let mut head = vec![11];
                head.extend_from_slice(&(data.len() as u32).to_be_bytes());
                (head, Zeroizing::new(data))
            }
        };
        let allowed = || {
            let st = self.state.lock().unwrap();
            (st.share || once)
                && st.grant == grant
                && st.current(peer)
                && started.elapsed() < Duration::from_secs(if images { 30 } else { 4 })
        };
        if !allowed() || !crate::desktop::unlocked() {
            return s.write_all(&[8]);
        }
        s.write_all(&header)?;
        for block in bytes.chunks(65536) {
            if !allowed() || (images && !crate::desktop::unlocked()) {
                return Err(error());
            }
            s.write_all(block)?;
        }
        let mut st = self.state.lock().unwrap();
        if st.current(peer) {
            st.last_transfer = Some((Instant::now(), "电脑 → 手机"));
        }
        Ok(())
    }
    pub fn probe(&self) {
        let mut st = self.state.lock().unwrap();
        if st.pending.is_none() && st.peer.is_some() {
            st.checking = true;
            st.peer.as_ref().unwrap().signal();
        }
    }
    pub fn is_current(&self, peer: &Arc<Peer>) -> bool {
        self.state.lock().unwrap().current(peer)
    }
    pub fn request(&self, done: impl FnOnce(Reply) + Send + 'static) -> Option<Arc<Peer>> {
        let mut st = self.state.lock().unwrap();
        if st.pending.is_some() {
            return None;
        }
        let peer = st.peer.clone()?;
        st.pending = Some((Instant::now(), Box::new(done)));
        peer.signal();
        Some(peer)
    }
    fn serve(&self, socket: TcpStream) -> io::Result<()> {
        socket.set_nodelay(true)?;
        socket.set_read_timeout(Some(IO_TIMEOUT))?;
        socket.set_write_timeout(Some(IO_TIMEOUT))?;
        let conn = ServerConnection::new(self.config.clone()).map_err(io::Error::other)?;
        let mut s = StreamOwned::new(conn, socket);
        let kind = read::<1>(&mut s)?[0];
        let data = Zeroizing::new(read::<32>(&mut s)?);
        if kind == 1 || kind == 4 {
            let invite = if kind == 4 {
                Some(read::<16>(&mut s)?)
            } else {
                None
            };
            let deadline = {
                let mut st = self.state.lock().unwrap();
                if st.pairing.is_some() || st.phone.is_some() || (kind == 4 && invite != st.invite)
                {
                    return Err(error());
                }
                let end = st.until.filter(|t| *t > Instant::now()).ok_or_else(error)?;
                st.pairing = Some(s.sock.try_clone()?);
                st.invite = None;
                end
            };
            let result = self.pair(&mut s, &data, deadline);
            let mut st = self.state.lock().unwrap();
            // A cancelled worker must not clear a newer invitation.
            if st.until == Some(deadline) {
                st.cancel_pairing();
            }
            drop(st);
            (self.changed)();
            return result;
        }
        if !matches!(kind, 2 | 3 | 5..=13) {
            return Err(error());
        }
        let model = if matches!(kind, 5..=7 | 9) {
            let len = read::<1>(&mut s)?[0] as usize;
            if !(1..=80).contains(&len) {
                return Err(error());
            }
            let mut buf = vec![0; len];
            s.read_exact(&mut buf)?;
            let name = String::from_utf8(buf).map_err(|_| error())?;
            if !device_name(&name) {
                return Err(error());
            }
            Some(name)
        } else {
            None
        };
        let version = if matches!(kind, 7 | 9) {
            let n = read::<1>(&mut s)?[0] as usize;
            if !(1..=32).contains(&n) {
                return Err(error());
            }
            let mut bytes = vec![0; n];
            s.read_exact(&mut bytes)?;
            if !bytes
                .iter()
                .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-'))
            {
                return Err(error());
            }
            Some(String::from_utf8(bytes).map_err(|_| error())?)
        } else {
            None
        };
        let digest = hash(&data[..])?;
        let peer = Arc::new(Peer {
            socket: s.sock.try_clone()?,
            wake: event()?,
        });
        {
            let mut st = self.state.lock().unwrap();
            if !st.phone.is_some_and(|v| bool::from(v.ct_eq(&digest))) {
                return Err(error());
            }
            if kind == 12 {
                // The alternate route has a different source IP. Authenticate it without
                // replacing the active connection, waking it or reading either clipboard.
                let ready = st.version.is_some()
                    && st.peer.is_some()
                    && st.pending.is_none()
                    && !st.checking
                    && !st.usb;
                st.handoff = if ready {
                    Some(Handoff {
                        source: s.sock.peer_addr()?.ip(),
                        checked: Instant::now(),
                        previous: st.last_issue,
                    })
                } else {
                    None
                };
                drop(st);
                return s.write_all(&[if ready { 5 } else { 8 }]);
            }
            if matches!(kind, 10 | 11) {
                let source = s.sock.peer_addr()?.ip();
                let active = st.peer.clone().filter(|p| {
                    st.version.is_some() && p.socket.peer_addr().is_ok_and(|a| a.ip() == source)
                });
                drop(st);
                let Some(active) = active.filter(|_| !APK.is_empty()) else {
                    return s.write_all(&[8]);
                };
                let version = env!("CARGO_PKG_VERSION").as_bytes();
                let digest = hash(APK)?;
                s.write_all(&[5])?;
                s.write_all(&BUILD.to_be_bytes())?;
                s.write_all(&[version.len() as u8])?;
                s.write_all(version)?;
                s.write_all(&(APK.len() as u32).to_be_bytes())?;
                s.write_all(&digest)?;
                if kind == 11 {
                    let started = Instant::now();
                    for part in APK.chunks(32768) {
                        if started.elapsed() > Duration::from_secs(30)
                            || !self.state.lock().unwrap().current(&active)
                        {
                            return Err(error());
                        }
                        s.write_all(part)?;
                    }
                }
                return s.flush();
            }
            if kind == 8 {
                // A phone wake must get a response on the original connection.
                let source = s.sock.peer_addr()?.ip();
                let active = st
                    .peer
                    .as_ref()
                    .filter(|p| {
                        st.version.is_some() && p.socket.peer_addr().is_ok_and(|a| a.ip() == source)
                    })
                    .ok_or_else(error)?;
                active.signal();
                drop(st);
                return s.write_all(&[5]);
            }
            if matches!(kind, 3 | 13) {
                // A one-shot pull must never replace or cancel the primary session.
                let grant = st.grant;
                let source = s.sock.peer_addr()?.ip();
                let active = st
                    .peer
                    .clone()
                    .filter(|p| st.share && p.socket.peer_addr().is_ok_and(|a| a.ip() == source));
                let images = kind == 13 && st.images;
                let once = st.once && active.is_some();
                if once {
                    st.share = false;
                    st.once = false;
                    st.images = false;
                }
                drop(st);
                if once {
                    if let Some(p) = active.as_ref() {
                        p.signal()
                    }
                    (self.changed)();
                }
                return match active {
                    Some(p) => self.send_desktop(&mut s, &p, grant, images, once),
                    None => s.write_all(&[8]),
                };
            }
            let source = s.sock.peer_addr()?.ip();
            if let Some(check) = st.handoff.take().filter(|c| {
                kind == 9 && c.source == source && c.checked.elapsed() < Duration::from_secs(10)
            }) {
                st.switches += 1;
                st.last_issue = check.previous;
            } else {
                if st.peer.is_some() {
                    st.last_issue = Some("旧连接被新连接替换");
                }
                if st.last_issue.is_some() {
                    st.reconnects += 1;
                }
            }
            st.stop();
            st.usb = kind == 9;
            st.version = version;
            st.since = Some(Instant::now());
            st.last_response = st.since;
            st.model = model;
            st.peer = Some(peer.clone());
        }
        (self.changed)();
        let result = self.session(&mut s, &peer, kind);
        let mut st = self.state.lock().unwrap();
        if st.current(&peer) {
            st.stop();
            st.timed_out = result.as_ref().is_err_and(|e| {
                matches!(
                    e.kind(),
                    io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock
                )
            });
            st.last_issue = Some(if st.timed_out {
                "手机响应超时"
            } else {
                "手机断开或网络中断"
            });
        }
        drop(st);
        (self.changed)();
        result
    }
    fn pair(&self, s: &mut Tls, nonce: &[u8; 32], deadline: Instant) -> io::Result<()> {
        let digest = hash(&[&self.cert[..], nonce].concat())?;
        let code = digest[..6]
            .iter()
            .map(|b| format!("{b:02X}"))
            .collect::<String>();
        let (tx, rx) = mpsc::channel();
        {
            let mut st = self.state.lock().unwrap();
            if st.until != Some(deadline) {
                return Err(error());
            }
            st.approval = Some((code, tx));
        }
        s.write_all(&[7])?;
        (self.changed)();
        if rx.recv_timeout(deadline.saturating_duration_since(Instant::now())) != Ok(true) {
            return Err(error());
        }
        let left = deadline.saturating_duration_since(Instant::now());
        s.sock
            .set_read_timeout(Some(left.min(Duration::from_secs(90))))?;
        if read::<1>(s)? != [3] {
            return Err(error());
        }
        let token = Zeroizing::new(random()?);
        s.write_all(&token[..])?;
        s.sock.set_read_timeout(Some(IO_TIMEOUT))?;
        if read::<1>(s)? != [4] {
            return Err(error());
        }
        let mut st = self.state.lock().unwrap();
        if st.until != Some(deadline) || Instant::now() >= deadline || st.phone.is_some() {
            return Err(error());
        }
        let digest = hash(&token[..])?;
        save(&self.dir.join("phone.bin"), &digest)?;
        st.phone = Some(digest);
        st.pairing = None;
        st.until = None;
        drop(st);
        s.write_all(&[5])
    }
    fn session(&self, s: &mut Tls, p: &Arc<Peer>, kind: u8) -> io::Result<()> {
        s.write_all(&[5])?;
        if kind >= 5 {
            let name = std::env::var("COMPUTERNAME")
                .ok()
                .filter(|n| device_name(n))
                .unwrap_or_else(|| "Windows".into());
            s.write_all(&[name.len() as u8])?;
            s.write_all(name.as_bytes())?;
        }
        let modern = matches!(kind, 7 | 9);
        let mut sent = 0;
        if modern {
            let version = env!("CARGO_PKG_VERSION").as_bytes();
            s.write_all(&[version.len() as u8])?;
            s.write_all(version)?;
            sent = self.state.lock().unwrap().permission();
            s.write_all(&[sent])?;
        }
        let network = event()?;
        // USB sessions report screen state immediately, including reconnects while asleep.
        if kind == 9 {
            p.signal();
        }
        let mut interval = 30_000;
        s.sock.set_read_timeout(Some(Duration::from_secs(4)))?;
        loop {
            let signalled = p.wait(&network, interval)?;
            let (pull, verify_wake) = {
                let mut st = self.state.lock().unwrap();
                if !st.current(p) {
                    return Err(error());
                }
                // A hotkey queued behind a slow heartbeat must not trigger a late read.
                if signalled
                    && st
                        .pending
                        .as_ref()
                        .is_some_and(|(t, _)| t.elapsed() >= Duration::from_secs(3))
                {
                    let (_, done) = st.pending.take().unwrap();
                    drop(st);
                    done(Err("连接响应过慢，请重新按快捷键"));
                    continue;
                }
                let requested = signalled && st.pending.is_some();
                (requested && !st.usb_sleep, requested && st.usb_sleep)
            };
            let command = if modern && !pull {
                sent = self.state.lock().unwrap().permission();
                sent
            } else {
                pull as u8
            };
            s.write_all(&[command])?;
            if !pull {
                interval = match read::<1>(s)?[0] {
                    0 => 30_000,
                    // FD_CLOSE, an authenticated wake or a manual probe still wakes the wait.
                    9 if kind == 9 => u32::MAX,
                    9 if kind >= 6 => 60_000,
                    _ => return Err(error()),
                };
                let mut st = self.state.lock().unwrap();
                let asleep = interval == u32::MAX;
                if st.current(p) {
                    st.last_response = Some(Instant::now());
                }
                // An explicit shortcut can race with wake. Check screen state before
                // asking the phone to open its clipboard, never queue a read until unlock.
                let denied = if verify_wake && st.current(p) {
                    if asleep {
                        st.pending.take()
                    } else {
                        p.signal();
                        None
                    }
                } else {
                    None
                };
                if st.current(p) && (st.checking || st.usb_sleep != asleep) {
                    st.usb_sleep = asleep;
                    st.checking = false;
                    drop(st);
                    (self.changed)();
                } else {
                    drop(st);
                }
                if let Some((_, done)) = denied {
                    done(Err("手机仍在待机，解锁后请重新按快捷键"));
                }
                continue;
            }
            if interval != u32::MAX {
                interval = 30_000;
            }
            let result = reply(s)?;
            let mut st = self.state.lock().unwrap();
            if !st.current(p) {
                return Err(error());
            }
            st.last_response = Some(Instant::now());
            let (_, done) = st.pending.take().ok_or_else(error)?;
            // A grant change and a pull can share one wake event.
            if modern && st.permission() != sent {
                p.signal();
            }
            let notify = std::mem::take(&mut st.checking);
            drop(st);
            if notify {
                (self.changed)();
            }
            done(result);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn precise_permission_is_backward_compatible() {
        let mut s = State {
            share: true,
            once: true,
            images: true,
            ..Default::default()
        };
        for v in ["0.3.0-test6", "0.4.0-test1", "invalid"] {
            s.version = Some(v.into());
            assert_eq!(s.permission(), 11);
        }
        for v in ["0.4.0-test2", "0.4.0-test10", "0.4.0", "0.4.1", "1.0.0"] {
            assert!(detailed_grants(v))
        }
        s.version = Some("0.4.0-test2".into());
        assert_eq!(s.permission(), 13);
        s.once = false;
        assert_eq!(s.permission(), 15);
        s.persistent = true;
        assert_eq!(s.permission(), 12);
        s.images = false;
        assert_eq!(s.permission(), 14);
    }
    #[test]
    fn boundaries() {
        for s in [
            "", "\r", "\n", "\t", "\0", "\u{7f}", "\u{85}", "\u{2028}", "\u{2029}",
        ] {
            assert!(!valid(s))
        }
        assert!(valid(&"🍏".repeat(4096)));
        assert!(!valid(&"🍏".repeat(4097)));
        assert!(local("172.31.1.2".parse().unwrap()));
        assert!(!local("172.32.1.2".parse().unwrap()));
    }
    #[test]
    fn reject_invalid_frames() {
        for b in [
            &[1u8, 0, 0][..],
            &[1, 64, 1],
            &[1, 0, 1, 255],
            &[1, 0, 2, 65],
            &[8],
        ] {
            assert!(reply(&mut &b[..]).is_err())
        }
        assert!(reply(&mut &[1, 0, 1, 10][..]).unwrap().is_err());
        for size in [0u32, 20971521, u32::MAX, 32] {
            let mut b = vec![11];
            b.extend_from_slice(&size.to_be_bytes());
            assert!(reply(&mut &b[..]).is_err());
        }
    }
}
