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
>
> **完整说明见 [CHANGES-dbyw09.md](CHANGES-dbyw09.md)。**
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

- Shortcuts & Hotkeys  
  - App Switching (`Command+Tab` or `Alt+Tab`)
  - Arrow keys for general navigation
  - `Escape` for `Back` functionality
  - +++
- Clipboard integration
  - Text (of any kind) is supported
  - __Bitmap is **NOT** supported currently, but is next on the list__
- Simple gesture support 
  - Pull down on the status bar
  - Pull up for all apps, etc
- **Content Scrolling is not functional with gestures or click & drag, BUT arrow keys in many apps will work.**
- **IMPORTANT: TLS is Supported, but individual client certificates are not.**  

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

TLS is supported, but individual client certificates are not.

> **IMPORTANT**: TLS is Supported, but individual client certificates are not as shown in the screenshot below.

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