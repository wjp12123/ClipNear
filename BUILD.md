# 构建说明

新版 Windows x64 客户端见 [Rust 构建与对照测试](windows-rust/README.md)。以下脚本构建安卓 v0.2.0-rc4 及 C# 回退版 ClipNear-CSharp.exe。

## 安卓与 C# 回退版

本版在 Windows 上直接调用工具链，无需 Gradle 或 Node。安卓首次构建从 Maven Central 下载 ZXing Core 3.5.3 到 BuildDir，校验 SHA-256 后使用。离线构建可预先将 zxing-core-3.5.3.jar 放入该目录。扫码依赖许可见 QR-LICENSES.txt。源码位于 `android` 和 `windows`。Windows 0.1.2 和协议测试指定 x86 目标以减少常驻内存，可在支持 32 位应用的 64 位 Windows 运行。

## 工具版本

- PowerShell 7，Windows 10/11 和 .NET Framework 4.8 系列。使用 Visual Studio 的 Roslyn C# 编译器 `csc.exe`，本次测试为 4.12。请在开发者终端中运行，或用 `CSC_PATH` 指定编译器路径。
- JDK 21，Kotlin/JVM 编译器和标准库 2.1.21，Android SDK Platform 36 和 Build Tools 36.1.0。
- `JAVA_HOME` 指向含 java、javac、keytool、jar 的 JDK。精简 JDK 缺少 jar 时，可用 `JAR_EXE` 指定完整路径。此次使用 JBR 21 编译和运行工具，jar 来自 JDK 24。
- `KOTLIN_HOME` 指向含 lib/kotlin-compiler.jar 和 lib/kotlin-stdlib.jar 的目录，`ANDROID_HOME` 指向 Android SDK。若解压版 Build Tools 的目录名不同，请将实际目录传给 `-BuildToolsDir`。

## 构建与测试

在源码根目录的 PowerShell 7 中运行。先退出正式版，避免测试监听端口冲突。

```powershell
$local = Join-Path (Split-Path $PWD -Parent) 'ClipNear-local'
.\build.ps1 -BuildDir "$local\obj" -OutDir "$local\release" -SigningDir "$local\signing"
.\tests\run.ps1 -BuildDir "$local\tests"
```

可加 `-Target windows` 或 `-Target android` 单独构建。测试进程仅监听本机回环地址，不需要手机，也不会操作系统剪贴板。它模拟手机验证协议，不能替代安卓系统权限与真实输入框测试。

安卓重试策略可在源码根目录单独执行 JVM 测试，不需要设备。使用已加入 PATH 的 Kotlin 编译器和 JDK。

```powershell
kotlinc android/src/RetryPlan.kt tests/RetryPlanTest.kt -include-runtime -d "$local/retry-test.jar"
java -jar "$local/retry-test.jar"
kotlinc android/src/Invite.kt tests/InviteTest.kt -include-runtime -d "$local/invite-test.jar"
java -jar "$local/invite-test.jar"
kotlinc android/src/Invite.kt android/src/Usb.kt tests/UsbTest.kt -include-runtime -d "$local/usb-test.jar"
java -jar "$local/usb-test.jar"
kotlinc android/src/FetchSlot.kt tests/FetchSlotTest.kt -include-runtime -d "$local/fetch-test.jar"
java -jar "$local/fetch-test.jar"
kotlinc android/src/DesktopText.kt tests/DesktopTextTest.kt -include-runtime -d "$local/text-test.jar"
java -jar "$local/text-test.jar"
kotlinc android/src/Update.kt tests/UpdateTest.kt -include-runtime -d "$local/update-test.jar"
java -jar "$local/update-test.jar"
```

首次构建 APK 会在指定的私有签名目录生成本地签名材料，口令由当前 Windows 用户的 DPAPI 保护。要覆盖升级须使用原签名，请妥善保管并排除在版本控制和发布包之外。本次构建的签名材料未收入交付包。在其他环境自行构建时，签名不同，可能要先卸载旧版并重新配对。

Windows 使用当前用户的 Run 启动项，命令为程序完整路径加 --tray。菜单负责开关。直接运行 EXE 仍显示主界面。手动退出时不会自动重启进程。

## USB 共享测试版

0.3.0-test1 只需构建 Android，Windows 沿用 RC4 的发现和取文协议。已配对手机从 [NetworkInterface](https://developer.android.com/reference/java/net/NetworkInterface#getNetworkInterfaces()) 查找 rndis、usb 或 ncm 开头且后缀为数字或空的接口，使用该接口的局域网 IPv4 和前缀计算定向广播地址。只接收同子网、正确端口和协议的发现响应，后续仍需通过原配对证书校验。自动发现、主连接、亮屏检查与反向取文使用同一共享接口。手动输入只尝试指定的局域网地址，无法识别共享接口时交由系统选路，不会将移动网络当作广播目标。

Android 16 及以上注册[共享接口变化回调](https://developer.android.com/reference/android/net/TetheringManager.TetheringEventCallback#onTetheredInterfacesChanged(java.util.Set))。旧系统或回调不可用时依靠插拔供电、网络变化、亮屏、返回前台和手动重试重新检查。保持健康的原连接，断开后优先尝试发现的 USB 地址，再回退当前可用的 Wi-Fi 或以太网。

## 实现索引

| 文件 | 职责 |
| --- | --- |
| android/src/Main.kt | 授权、配对核对、暂停和解除 |
| android/src/Wire.kt | TLS 客户端、证书固定、凭据保护与地址重新发现 |
| android/src/Usb.kt、TetherEvents.kt | USB 共享网卡识别、子网校验和 Android 16 及以上共享状态通知 |
| android/src/Remote.kt | 开机及更新恢复、设备连接服务、退避重连 |
| android/src/ReadOnce.kt | 仅在有请求时临时获取焦点、读取与内容检查 |
| windows/Link.cs | 一对一配对、TLS 服务、状态变化、心跳和远程读取 |
| windows/Desktop.cs | 窗口、托盘、全局快捷键和 Unicode 输入 |
| tests/LinkTests.cs | 回环协议测试 |

手机主动连接电脑，仅接受私有 IPv4 或链路本地地址。第一次在两端核对配对码后，手机固定电脑证书，后续通过 TLS 1.2 向电脑证明配对身份。手机使用 Android Keystore 保护配对材料，电脑使用当前用户 DPAPI，存放在 `%LOCALAPPDATA%\ClipNear`。不需要安装系统根证书。

0.4.0-test2 构建号 17。只在手机报告支持的新版版本号时扩展主连接授权状态字节。10 为关闭，12 为长期，13 为仅下一次，14 为旧版仅文字授权，15 为程序退出前。兼容旧端时继续使用 10 至 12，其中 11 为临时授权。字段按连接和传输方向区分，主连接授权状态不改变短连接请求及图片帧协议。窗口站隔离不可用时只运行合成标记测试，不使用真实剪贴板。

0.4.0-test1 构建号 16。主连接继续使用命令 1，手机在电脑报告 0.4 及以上时允许返回图片。反向获取使用单独的请求 13，旧版请求 3 只返回文字。图片帧由类型 11、四字节大端长度和 PNG/JPEG 数据构成，上限 20 MiB。状态 9 和 10 表示图片不支持或超限。两端拒绝锁屏、已标记敏感或越界的内容。输出文件内置的手机包仍使用原有更新协议。

Windows 旧持久授权记录 v1 仅开放文字，新授权记录 v2 可读文字及图片。单次授权在互斥锁内消耗，旧请求以授权代数校验撤销。Android 分享入口只接收单图并弹窗确认，接收端 ContentProvider 不导出，通过系统剪贴板临时授予只读 URI。Android 端测试按原命令运行，Windows 新增 image 依赖，仅编入 PNG 和 JPEG 编解码。

test6 新增短连接请求 12。手机在备选 USB 路径上校验固定的电脑证书并提交原配对凭据，电脑允许来源 IP 与主连接不同。只有已有带版本信息的主连接、无待处理取文或连接检测时才返回 5，否则返回 8 或关闭。此请求不替换主连接、不通知主连接、不触碰文字或授权。手机确认旧连接未改变、仍亮屏且空闲后才切换，复用类型 9 建立 USB 主连接。插电事件、共享状态回调、应用启动及原有局域网心跳触发检查，不增加常驻定时器。

test5 新增独立请求 10（查询）和 11（下载）。两者均使用现有 TLS 通道与配对凭据，要求来源与当前已认证的新版主连接相同。无包或无有效主连接返回 8。成功返回 5、四字节构建号、一字节版本长度、ASCII 版本、四字节包长和 32 字节 SHA-256，整数使用大端序。只有 11 追加 APK，最大 16 MiB。下载时手机重新核对查询结果，校验后沿用系统安装流程。Windows 只提供构建时内置的文件，不开放目录或额外端口。

test4 仅在识别出 USB 共享接口时尝试主连接类型 9，复用类型 7 的身份验证、版本与授权字段。旧端不接受时回退。进入连接后立即检查屏幕状态，熄屏和亮屏通过已配对的类型 8 短连接请求主连接重新检查。仅类型 9 收到心跳回复 9 时，Windows 改为事件等待，安卓同时暂停主连接空闲读取超时。收到回复 0 后恢复 30 秒间隔。手动检测和取文仍有超时。

RC4 主连接类型 7 在设备名后交换长度前缀版本号，电脑随后给出授权状态。10 表示未授权，11 表示本次运行，12 表示长期授权。心跳和授权变化时发送同样的状态字节，手机按亮灭屏回复 0 或 9。类型 8 是已配对手机通过同地址短连接唤醒主连接的请求，手机以原连接是否收到消息判断活性。所有连接仍需要证书固定与配对验证。

空闲心跳不读取剪贴板。RC3 会话类型 6 沿用类型 5 的设备名握手，心跳回复 0 时下次间隔 30 秒，回复 9 时为 60 秒。旧版电脑关闭未知会话后，手机在类型 7 重试一次，之后依次尝试 6、5 和 2。5 和 2 只回复 0。建立连接后重置选择，下次从 7 开始。已连接的 Rust 端等待响应的单次读取超时为 4 秒。安卓等待下条指令的超时分别为 45 秒和 75 秒。

手机先尝试上次地址，失败后按需进行局域网发现。网络可用时退避从 1 秒开始，亮屏上限 30 秒，熄屏上限 120 秒。熄屏连续失败超过 7 次后，发现广播由每 3 次尝试一次降到每 6 次一次。没有可用局域网时主要等待网络回调和唤醒，另每 15 分钟复查一次。

手机端 test3 从 Gitee 的 wjp23/ClipNear 主分支读取 UPDATE.txt 和 ClipNear.apk，仅允许一次 HTTPS 跳转到 raw.giteeusercontent.com 下的相同路径。Windows 和旧手机端读取 GitHub 的 wjp12123/ClipNear 主分支 UPDATE.txt。两端共同发布时同步递增安卓 versionCode 与 windows-rust/src/link.rs 的 BUILD。发布清单为 UTF-8 纯文本，五行依次为构建号、版本、单行发布说明、ClipNear.exe 和 ClipNear.apk 的 SHA-256 十六进制值。打包后按最终签名产物更新清单及 SHA256SUMS.txt，与安装包一起提交。不要把开发分支当作公开更新源。

Android 17 上面向 API 37 构建时需要重新适配本地网络权限。本版目标 API 36。

设计依据包括 [Android 剪贴板接口](https://developer.android.com/reference/android/content/ClipboardManager)、[连接设备前台服务](https://developer.android.com/develop/background-work/services/fgs/service-types)、[Android 局域网访问规则](https://developer.android.com/privacy-and-security/local-network-permission) 和 [小米自启动说明](https://dev.mi.com/xiaomihyperos/documentation/detail?pId=1624)。参考了 [UniClipboard 的悬浮窗实现思路](https://github.com/UniClipboard/UniClipboard/blob/main/app/expo/modules/unic-engine/android/src/main/java/app/uniclipboard/engine/OverlayClipboardController.kt)，未引入其应用或后台同步引擎。
