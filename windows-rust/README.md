# ClipNear Windows 0.4.0-test1

Windows 10/11 x64，原生 Win32 窗口和托盘。对接 Android 0.4.0-test1，兼容 Android 0.1.2，协议和本地配对格式与旧 Windows 版兼容。首次启动请直接运行 ClipNear.exe。单击托盘图标打开面板，右键管理自启动或退出。

## 构建

在本目录使用 x64 Visual Studio 开发者 PowerShell，安装 Rust stable MSVC、C++ 构建工具和 Windows SDK，确保 rc.exe 在 PATH 中，或通过 RC_EXE 指定。发布时可运行下列命令隐藏构建机目录。示例使用 PowerShell 7。

需要支持从已配对电脑更新手机时，先构建并验证同版本、同构建号的签名 APK。在下列命令前执行 `$env:CLIPNEAR_APK=(Resolve-Path '实际目录/ClipNear.apk').Path`。未设置时生成不内置 APK 的电脑端。构建后通过「本地诊断」确认是否内置。

```powershell
$env:CARGO_ENCODED_RUSTFLAGS = @('-C','target-feature=+crt-static','--remap-path-prefix',"$HOME=/build/user") -join [char]31
cargo build --locked --release
cargo test --locked
```

可选测试 `cargo run --release --locked --example clipboard_lab` 使用独立的非交互窗口站检查系统剪贴板格式、敏感标记和文本恢复。系统不允许创建窗口站时打印 SKIP，不得改为在日常剪贴板上运行，跳过不计为通过。

将 target/release/clipnear-rust.exe 复制为 ClipNear.exe。测试时在本目录运行以下命令。对照测试需要 Roslyn csc.exe，可通过 CSC_PATH 指定。TCP 和 UDP 端口 45673 仅绑定本机回环，临时配对与正式版隔离。报告仅包含状态、耗时和内存数值。

```powershell
./tests/compare.ps1 -Reverse
```

配对文件由 Windows 当前用户 DPAPI 保护。只有用户明确确认长期授权后才写入 allow.bin，内容绑定当前配对，旧授权不能沿用到新配对。读取失败时默认拒绝。证书由系统生成，TLS 1.2 使用 rustls。仅在本机按下快捷键后请求手机文字。反向请求通过独立短连接，仅允许已授权且主连接在线的配对设备。二维码由 qrcodegen 在本地生成。输入前再次检查前台窗口、焦点、按键和时限。手机断开或焦点变化时，请重新按快捷键。请勿在终端或密码框测试。

取文快捷键在面板底部修改。四组修饰键可搭配 A–Z、0–9 和 F1–F11。应用时先注册新组合，设置保存成功后再释放旧组合。hotkey.dat 仅保存修饰键和主键两个字节，不涉及配对信息。回环测试使用 Ctrl + Alt + F8 作为默认值，禁用实际文本输入。

「检测连接」通过主连接发起心跳。已连接会话单次读取等待 4 秒。因心跳阻塞而排队达到 3 秒的请求会取消，需要再按一次快捷键。熄屏的长心跳间隔不会阻止快捷键唤醒连接线程。
