#![windows_subsystem = "windows"]
mod desktop;
mod identity;
mod link;
mod picture;
mod ui;
use std::{
    net::Ipv4Addr,
    path::PathBuf,
    ptr::{null, null_mut},
};
use windows_sys::{
    core::w,
    Win32::{
        Foundation::{GetLastError, ERROR_ALREADY_EXISTS},
        System::Threading::CreateMutexW,
        UI::WindowsAndMessaging::{FindWindowW, MessageBoxW, PostMessageW, MB_ICONERROR},
    },
};

fn main() {
    let tray = std::env::args_os().any(|s| s == "--tray");
    unsafe {
        // Same mutex as ClipNear 0.1.2. Do not open state until we own it.
        let lock = CreateMutexW(null(), 1, w!("Local\\ClipNear.Desktop.1"));
        if lock.is_null() || GetLastError() == ERROR_ALREADY_EXISTS {
            if !tray {
                let window = FindWindowW(null(), ui::TITLE);
                if !window.is_null() && PostMessageW(window, ui::OPEN, 0, 0) != 0 {
                    return;
                }
                MessageBoxW(
                    null_mut(),
                    w!("ClipNear 已运行或无法获得单实例锁。请先从托盘退出旧版。"),
                    w!("ClipNear"),
                    MB_ICONERROR,
                );
            }
            return;
        }
    }
    let Some(base) = std::env::var_os("LOCALAPPDATA") else {
        return;
    };
    let result = ui::run(
        PathBuf::from(base).join("ClipNear"),
        Ipv4Addr::UNSPECIFIED,
        43782,
        tray,
        |_| {},
    );
    if result.is_err() {
        unsafe {
            MessageBoxW(
                null_mut(),
                w!("启动失败。请检查端口 43782、用户配对目录及托盘是否可用。"),
                w!("ClipNear"),
                MB_ICONERROR,
            );
        }
    }
}
