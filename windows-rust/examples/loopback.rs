// Local test adapter only. Separate binary. No LAN, user state or text injection.
#[allow(dead_code)]
#[path = "../src/picture.rs"]
mod picture;
mod desktop {
    use std::sync::{mpsc, Mutex};
    pub static DELAY: Mutex<Option<mpsc::Receiver<()>>> = Mutex::new(None);
    pub fn unlocked() -> bool {
        true
    }
    pub static IMAGE: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);
    pub fn read(images: bool) -> Result<crate::link::Content, u8> {
        if IMAGE.swap(false, std::sync::atomic::Ordering::SeqCst) {
            if !images {
                return Err(3);
            }
            use image::ImageEncoder;
            let mut png = vec![];
            image::codecs::png::PngEncoder::new(&mut png)
                .write_image(&[16, 32, 48, 128], 1, 1, image::ExtendedColorType::Rgba8)
                .unwrap();
            return Ok(crate::link::Content::Image(png));
        }
        let pending = DELAY.lock().unwrap().take();
        if let Some(rx) = pending {
            println!("reading");
            rx.recv_timeout(std::time::Duration::from_secs(4))
                .map_err(|_| 4u8)?;
        }
        Ok(crate::link::Content::Text("测试文 🍏".into()))
    }
}
#[path = "../src/identity.rs"]
mod identity;
#[path = "../src/link.rs"]
mod link;
#[allow(dead_code)] // The test host never reopens an existing window.
#[path = "../src/ui.rs"]
mod ui;
use std::{
    io::{self, BufRead},
    net::Ipv4Addr,
    thread,
};
use windows_sys::Win32::{
    System::Threading::GetCurrentThreadId,
    UI::WindowsAndMessaging::{PostThreadMessageW, WM_QUIT},
};
fn main() -> io::Result<()> {
    let name = std::env::args().nth(1).unwrap();
    assert!(name.len() == 32 && name.bytes().all(|c| c.is_ascii_hexdigit()));
    let dir = std::env::temp_dir().join(format!("clipnear-lab-{name}"));
    ui::run(dir, Ipv4Addr::LOCALHOST, 45673, true, |link| {
        let id = unsafe { GetCurrentThreadId() };
        thread::spawn(move || {
            let mut requested = None;
            let mut resume = None;
            println!("ready");
            for input in io::stdin().lock().lines().map_while(Result::ok) {
                match input.as_str() {
                    "quit" => break,
                    "arm" => {
                        link.arm(true);
                        println!("ok")
                    }
                    "invite" if !std::io::IsTerminal::is_terminal(&io::stdout()) => {
                        // Isolated fixture only. Send directly to the test driver's pipe.
                        println!("{}", link.invitation("192.168.1.2").unwrap_or_default())
                    }
                    "cancel" => {
                        link.arm(false);
                        println!("ok")
                    }
                    "model" => println!("{}", link.view().model.as_deref() == Some("测试手机")),
                    "switches" => println!("{}", link.view().switches),
                    "sleep" => println!("{}", if link.view().usb_sleep { "yes" } else { "no" }),
                    "health" => {
                        let v = link.view();
                        println!(
                            "{}",
                            if v.timed_out {
                                "timeout"
                            } else if v.checking {
                                "checking"
                            } else if v.online {
                                "online"
                            } else {
                                "offline"
                            }
                        );
                    }
                    "state" => {
                        let v = link.view();
                        println!(
                            "{}",
                            if v.online {
                                "online"
                            } else if v.paired {
                                "paired"
                            } else {
                                "new"
                            }
                        )
                    }
                    "current" => {
                        println!("{}", requested.as_ref().is_some_and(|p| link.is_current(p)))
                    }
                    "hold" => {
                        let (tx, rx) = std::sync::mpsc::channel();
                        *desktop::DELAY.lock().unwrap() = Some(rx);
                        resume = Some(tx);
                        println!("ok");
                    }
                    "release" => {
                        resume.take().unwrap().send(()).unwrap();
                        println!("ok");
                    }
                    "diag" => println!(
                        "{}",
                        if link.diagnostics().contains("Android 0.2.0")
                            && link.diagnostics().contains("电脑 → 手机")
                        {
                            "yes"
                        } else {
                            "no"
                        }
                    ),
                    "image" => {
                        desktop::IMAGE.store(true, std::sync::atomic::Ordering::SeqCst);
                        println!("ok")
                    }
                    "once" => {
                        link.authorize(true, false, true).unwrap();
                        println!("ok")
                    }
                    "allow" | "deny" | "always" => {
                        link.set_sharing(input != "deny", input == "always")
                            .unwrap();
                        println!("ok")
                    }
                    "probe" => {
                        link.probe();
                        println!("ok")
                    }
                    "forget" => {
                        link.forget().unwrap();
                        println!("ok")
                    }
                    "read" => {
                        if let Some(peer) = link.request(|reply| {
                            println!(
                                "{}",
                                match reply {
                                    Ok(link::Received::Image(p))
                                        if p.size == (1, 1)
                                            && p.dib[124..] == [48, 32, 16, 128] =>
                                        "image",
                                    Ok(link::Received::Text(v)) if v == "测试文 🍏" => "text",
                                    Ok(_) => "mismatch",
                                    Err("连接已中断，请重试") => "dropped",
                                    Err(_) => "denied",
                                }
                            )
                        }) {
                            requested = Some(peer);
                        } else {
                            println!("busy")
                        }
                    }
                    _ => {
                        if let Some(expected) = input.strip_prefix("match ") {
                            let ok = link.view().code.as_deref() == Some(expected);
                            link.answer(ok);
                            println!("{}", if ok { "ok" } else { "mismatch" })
                        } else {
                            break;
                        }
                    }
                }
            }
            unsafe {
                PostThreadMessageW(id, WM_QUIT, 0, 0);
            }
        });
    })
}
