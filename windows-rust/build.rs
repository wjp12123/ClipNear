use std::{env, path::PathBuf, process::Command};
fn main() {
    println!("cargo:rerun-if-changed=app.rc");
    println!("cargo:rerun-if-changed=app.ico");
    println!("cargo:rerun-if-env-changed=RC_EXE");
    let res = PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("clipnear.res");
    let rc = env::var_os("RC_EXE").unwrap_or_else(|| "rc.exe".into());
    assert!(Command::new(rc)
        .args(["/nologo", "/fo"])
        .arg(&res)
        .arg("app.rc")
        .status()
        .expect("Set RC_EXE to Windows SDK rc.exe")
        .success());
    println!("cargo:rustc-link-arg={}", res.display());
}
