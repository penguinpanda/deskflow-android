# Deskflow Android

A **near** fully functional [Deskflow (deskflow.org)](https://deskflow.org) client for Android devices.

> ## ⚠️ 本分支：华为 DBY-W09 / Android 12 适配
>
> 这个 fork 在原项目基础上做了针对性改造，用于把**华为 MatePad 11（DBY-W09，Android 12 / HarmonyOS 4.2）**
> 接进一套 Windows + Ubuntu + 平板的 Deskflow 键鼠共享网格。
>
> 主要改动：
>
> - 支持 **Android 12**（上游要求 Android 14），并修复了三个只在 API 33+ 存在的调用导致的崩溃
> - **双向 TLS 客户端证书**（Deskflow 1.27 强制要求）
> - 完整的**简体中文界面**
> - 点击 / 拖拽 / 滚轮 / 长按的注入逻辑修复
> - 连接稳定性：socket 空转、断线不重连、心跳误判断线
> - **UHID 虚拟鼠标键盘**：通过 `/dev/uhid` 注册真实的 HID 设备，输入走 Android 原生输入栈，
>   于是系统光标、实时拖拽、惯性滚动、原生长按、中文输入法全部可用（见下方「原生输入」）
> - Windows 侧 adb 接口 GUID 修复 + 自愈计划任务，换 USB 口后自动恢复
>
> **完整说明见 [CHANGES-dbyw09.md](CHANGES-dbyw09.md)。**
>
> ### 原生输入（UHID）
>
> 无障碍注入只能"合成手势"，做不出系统光标和实时拖拽。本分支额外提供一个运行在
> `app_process`（shell 身份）里的桥接进程，创建**虚拟 USB 鼠标 + 键盘**：
>
> ```
> Deskflow → 客户端 → 127.0.0.1:24801 → UHID 桥接 → /dev/uhid → Android 原生输入
> ```
>
> ```powershell
> pwsh -File tools/uhid/build-and-start.ps1        # 平板重启后需要执行一次
> pwsh -File tools/windows/install-watchdog.ps1    # Windows 侧自愈（管理员，一次即可）
> ```
>
> 桥接不可用时客户端会自动退回无障碍注入，功能降级但不会断开。
>
> 构建前必须先执行：
>
> ```powershell
> Copy-Item .env.example .env      # 填写自己的屏幕名 / 服务端地址
> pwsh -File tools/gen-client-cert.ps1
> .\gradlew.bat --no-daemon --no-build-cache assembleDebug
> ```
>
> 私钥、`.env` 均不入库。

> NOTE: Everything here in, assumes you already use Deskflow on your desktop &
> know how to configure a client/screen

## Table of Contents

<!-- TOC -->
* [Deskflow Android](#deskflow-android)
  * [Table of Contents](#table-of-contents)
  * [Features & Limitations](#features--limitations)
  * [Installation](#installation)
    * [Google Play](#google-play)
    * [Build manually](#build-manually)
  * [Config](#config-)
    * [Deskflow Server](#deskflow-server)
      * [TLS/SSL Security](#tlsssl-security)
    * [Deskflow Android (this app)](#deskflow-android-this-app)
      * [Setup Connection](#setup-connection)
      * [Keyboard (IME)](#keyboard-ime-)
      * [Start/Stop Connection](#startstop-connection)
<!-- TOC -->

## Features & Limitations

> 下面按**本分支（DBY-W09）**的实测状态描述；上游原文中已过时的限制一并更新了。

- Shortcuts & Hotkeys
  - App Switching (`Command+Tab` or `Alt+Tab`)
  - Arrow keys for general navigation
  - `Escape` for `Back` functionality
  - `Ctrl+Space` toggles the on-device input method
- Clipboard integration
  - Text (of any kind) is supported
  - __Bitmap is **NOT** supported currently, but is next on the list__
- Pointer & gestures
  - **UHID 模式**：系统光标、实时拖拽、滚动、长按/双击由 Android 原生输入栈处理
  - **无障碍回退模式**：指针为自绘箭头；拖拽在松手时重放整条轨迹（鸿蒙上 `continueStroke` 无声失效）；原地长按可能表现为点击
- Content scrolling
  - 滚轮可用（UHID 模式为原生滚轮；回退模式用 `ACTION_SCROLL` 节点滚动）
- TLS / certificates
  - 服务端与客户端的**双向 TLS 均支持**，每个设备一个客户端证书，指纹写入服务端 `trusted-clients`
- Input method
  - 键盘走 HID 时使用平板自己的输入法（华为拼音可正常出中文）
  - 中文模式下输入法会把半角符号转成全角（`[` → `【`），需要英文符号时切英文模式

## Installation


### Google Play

Coming soon

### Build manually

1. Clone the repository:  
   ```bash
   git clone git@github.com:jglanz/deskflow-android.git
   ```
2. Open the project in Android Studio.
3. Build and run the app on your Android device or emulator.

## Config 

### Deskflow Server

The only potential configuration change required by the Deskflow Android client, 
is the TLS configuration, described below.

#### TLS/SSL Security

This fork supports mutual TLS with a device-specific client certificate. The
server certificate chain and host name are validated against Android's trusted
certificate store. For a private Deskflow CA, install that CA as a trusted
credential on the tablet. Android's network security configuration trusts
system and user-installed CAs; the client does not accept arbitrary
server certificates.
For a legacy CN-only server certificate, set `DESKFLOW_SERVER_CERT_SHA256` in
`.env` to the server leaf certificate's SHA-256 fingerprint (colons optional).
When configured, the exact leaf certificate is the trust anchor and must match
that pin (its validity dates are still checked); update the pin whenever the
server certificate is renewed.

![Config Screenshot](docs/assets/screenshots/screenshot_tls_config.png)

### Deskflow Android (this app)

On first launch, you'll see a gear in the top right corner of the app,
press the gear (highlighted in the screenshot below) to open the configuration screen.

![Config Screenshot](docs/assets/screenshots/screenshot_tablet_home.png)

#### Setup Connection

The only configuration information required is:

![Config Screenshot](docs/assets/screenshots/screenshot_tablet_config.png)


- `Screen Name` the name you configured in the Deskflow Server.
- `Host` & `Port` of your Deskflow Server.
- `Use TLS` if your Deskflow Server is configured for TLS.

Press `Save` to save your configuration and return to the home screen.

> NOTE: As soon as you press `Save`, the app will attempt to connect to the Deskflow Server.

#### Keyboard (IME) 

> IMPORTANT: The Deskflow Android IME, **When Connected to a Deskflow Server**, will always attempt to force the `Deskflow Android Keyboard` ensuring seamless work between Deskflow Server & Client.
> In the case you don't want to use the Deskflow Android Keyboard, you can stop the connection to the Deskflow Server using the button in the top right corner of the app.

The Deskflow Android IME (Input Method Editor) is a custom keyboard that will show the current connection status and will look 
like this screen shot when connected:

![IME Screenshot](docs/assets/screenshots/screenshot_keyboard_ime_active.png)

#### Start/Stop Connection

There is a button in the top right corner of the app to start/stop the connection to the Deskflow Server.

This is useful if you want to either use the regular soft/hard keyboard functionality or simply want to disconnect from the Deskflow Server.
