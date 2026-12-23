// Local test adapter only. Separate binary. No LAN, user state or text injection.
mod desktop {
    pub fn read() -> Result<String, u8> {
        Ok("测试文 🍏".into())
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
                    "allow" | "deny" => {
                        link.set_sharing(input == "allow");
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
                                    Ok(v) if v == "测试文 🍏" => "text",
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
