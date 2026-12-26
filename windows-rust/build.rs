use std::{env, path::PathBuf, process::Command};
fn main() {
    println!("cargo:rerun-if-changed=app.rc");
    println!("cargo:rerun-if-changed=app.ico");
    println!("cargo:rerun-if-env-changed=RC_EXE");
    let res = PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("clipnear.res");
    println!("cargo:rerun-if-env-changed=CLIPNEAR_APK");
    let bundled = res.with_file_name("ClipNear.apk");
    if let Some(path) = env::var_os("CLIPNEAR_APK") {
        let apk = PathBuf::from(path).canonicalize().expect("CLIPNEAR_APK");
        println!("cargo:rerun-if-changed={}", apk.display());
        let size = std::fs::metadata(&apk).unwrap().len();
        assert!((1..=16 * 1024 * 1024).contains(&size));
        std::fs::copy(apk, bundled).unwrap();
    } else {
        std::fs::write(bundled, []).unwrap();
    }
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
