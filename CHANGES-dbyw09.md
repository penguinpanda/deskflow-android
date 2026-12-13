# DBY-W09 适配说明（相对上游 jglanz/deskflow-android）

本分支把 Deskflow Android 客户端适配到 **华为 MatePad 11（DBY-W09，Android 12 / HarmonyOS 4.2）**，
并把它接进一套三设备（Windows / Ubuntu / 平板）共用键鼠的 Deskflow 网格里。

## 一、构建适配

- `minSdk` 从 34 降到 **31**，Android 12 可以安装
- `iconics-typeface-library` 的 minSdk 同步降到 31
- 输出 APK 增加 `--no-build-cache` 说明：本项目缓存被污染过，会产出缺少 app 模块类的 APK

## 二、Android 12 兼容性修复（关键）

上游代码用到了若干 **API 33 才有** 的方法，在 Android 12 上会抛 `NoSuchMethodError`。
注意它是 `Error` 而不是 `Exception`，普通的 `catch (e: Exception)` 抓不住，会直接把进程打死。

| 位置 | 问题方法 | 修复 |
|---|---|---|
| `ConnectionServiceClient.onMessage` | `Bundle.getSerializable(key, Class)` | 改用 `androidx.core.os.BundleCompat` |
| `ConnectionService.setClipboardData` | 同上 | 同上 |
| `GlobalInputService.checkIMESetup` | `InputMethodManager.getCurrentInputMethodInfo()` | API<33 时用 `Settings.Secure.DEFAULT_INPUT_METHOD` + `inputMethodList` 反查 |

另外把 `onAccessibilityEvent()` / `onServiceConnected()` 整体包进 `try/catch (Throwable)`，
避免以后再出现框架方法不匹配时把无障碍服务（连同鼠标指针窗口）整个带走。

## 三、网络与连接

- **selector 空转**：socket 长期注册 `OP_WRITE` 会让 `select()` 立刻返回，线程 100% CPU。
  改为只在有数据待发时注册写事件，发完撤销。
- **stop() 自锁**：读取线程在 EOF 时调用 `stop()`，而 `stop()` 会 `join()` 自己 → 永久阻塞，
  表现为「界面还显示已连接、但永不重连」。加上同线程判断后恢复自动重连。
- **keep-alive**：服务器不发周期心跳时，客户端 7 秒就主动断线。改为只告警不断线。

## 四、双向 TLS

Deskflow 服务端强制要求客户端证书。新增：

- `app/src/main/java/org/tfv/deskflow/TlsClientIdentity.kt`：把 `res/raw` 里的 PEM 装进 KeyStore
- `client/.../net/TlsIdentity.kt`：给 SSLEngine 提供 KeyManager/TrustManager
- 私钥 **不入库**，用 `tools/gen-client-cert.ps1` 生成，指纹加入服务端 `trusted-clients`
- 服务端证书链及主机名由 Android 信任库校验；网络安全配置允许系统 CA 和用户安装的 CA，不再无条件信任任意证书
- 对私有、自签名或旧版 CN-only 服务端证书，可在 `.env` 配置叶证书 SHA-256 指纹固定；匹配的叶证书作为信任锚并校验有效期

## 五、输入注入

- 鼠标指针：`TYPE_ACCESSIBILITY_OVERLAY` 悬浮窗口
- 点击：`dispatchGesture` 100ms 点按
- 拖拽：按住时记录轨迹，松开后作为**单段笔画**回放（鸿蒙对 `continueStroke` 静默无效）
- 滚轮：在光标位置合成上下滑动
- 长按：按下超过 250ms 才移动时，路径开头重复起点，形成「先按住再拖」

## 六、界面本地化

- `res/values-zh/strings.xml`：完整简体中文
- `res/raw-zh/global_actions_defaults.json`、`res/raw-zh/editor_actions_defaults.json`：快捷键名称中文
- 跟随系统语言自动切换，英文仍为默认回退

## 七、已知限制

1. 无障碍回退模式的拖拽不是实时的（松手后回放），鸿蒙限制；UHID 模式走原生输入
2. 无障碍回退模式原地长按会被判成点击（判定只看位移）；UHID 模式走原生输入
3. PC 端中文输入法的候选词无法传递给平板（Deskflow 只转发按键）

## 八、本地配置（.env）

屏幕名、服务端地址等属于个人环境的值**不写死在代码里**，改为构建期从仓库根目录的 `.env` 注入 `BuildConfig`：

| 键 | 说明 | 缺省值 |
|---|---|---|
| `DESKFLOW_SCREEN_NAME` | 平板在 Deskflow 网格中的屏幕名 | `Deskflow-Android` |
| `DESKFLOW_SERVER_ADDRESS` | 服务端 IP / 主机名 | 空 |
| `DESKFLOW_SERVER_PORT` | 服务端端口 | `24800` |
| `DESKFLOW_USE_TLS` | 是否双向 TLS | `true` |

`.env` 已被 `.gitignore` 忽略，仓库里只有 `.env.example`。首次构建：

```powershell
Copy-Item .env.example .env
# 按自己的环境修改 .env
```

对应代码：`AppPrefsSerializer.defaultValue` 和 `newDefaultAppPrefs()` 都改读 `BuildConfig.DESKFLOW_*`。

## 九、UHID 虚拟 HID（可选，但推荐）

无障碍手势在这台鸿蒙平板上不可靠（`continueStroke` 无效、合成手势会被系统手势区吞掉），
所以另外做了一条**系统级**的输入通道：

```
电脑键鼠 → Deskflow → 平板客户端 → 127.0.0.1:24801 → UHID 桥接 → /dev/uhid → Android 输入栈
```

桥接进程（`tools/uhid/UhidBridge.java`）以 **shell 身份** 通过 `app_process` 运行，
在 `/dev/uhid` 上创建一个复合 HID 设备（鼠标 + 键盘），Android 会把它们识别成两个真正的 USB 设备：

```
Deskflow Virtual Input Mouse     BTN_MOUSE / REL_X / REL_Y / REL_WHEEL
Deskflow Virtual Input Keyboard  KEY_A ... KEY_ENTER ...
```

客户端连上桥接后自动切换：**隐藏自绘指针、改用系统光标**，鼠标/键盘事件直接写 HID，
不再走无障碍注入。于是拖拽、滚轮、长按、双击拖动全部是 Android 原生行为。

启动方式（平板每次重启后需执行一次）：

```powershell
pwsh -File tools/uhid/build-and-start.ps1
```

脚本会编译、推送、杀掉旧进程、关闭幻影进程清理，然后启动桥接。

使用 UHID 时建议把平板默认输入法切回系统自带的（中文输入才正常）：

```powershell
adb shell ime set com.huawei.ohos.inputmethod/com.android.inputmethod.latin.LatinIME
```

桥接没启动时，客户端会自动退回原来的无障碍注入逻辑。

## 十、构建

```powershell
pwsh -File tools/gen-client-cert.ps1        # 首次构建前必须执行
$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-17.0.7.7-hotspot'
.\gradlew.bat --no-daemon --no-build-cache assembleDebug
```

## 十一、稳定性与手感打磨（2026-12 补充）

### 1. Windows 上 adb 看不到平板

换 USB 口后 `adb devices` 变空，而设备管理器一切正常。原因是 Windows 把平板的
vendor 接口绑到了通用 `winusb.inf`（设备上报 `MS_COMP_WINUSB`），该驱动**不注册
Android ADB 接口 GUID** `{F72FE0D4-CBCB-407D-8814-9ED673D0DD6B}`，而 adb 只按这个 GUID 枚举。

修复：给设备实例的 `Device Parameters` 追加该 GUID 并重启设备。

```powershell
pwsh -File tools/windows/fix-adb-interface-guid.ps1   # 需管理员
```

注意：GUID 是**按设备实例**保存的，换口会产生新实例，需要重新执行。

### 2. 自愈计划任务

换口、拔插、平板重启后，上面的 GUID 和 UHID 桥接都可能失效。装一个计划任务在**设备接入时**自检：

```powershell
pwsh -File tools/windows/install-watchdog.ps1   # 需管理员，执行一次
```

它会：补 GUID → 重启 adb server → 重新拉起 UHID 桥接。日志
`C:\ProgramData\DeskflowInput\watchdog.log`。

### 3. 指针速度

Android 对鼠标做**按事件/按帧的速度加速**，一次把整段位移塞进一条 HID 报告会让光标"飞"。

- 先按 12 单位拆分成多条报告（`sendMouseMoveSmooth`）：解决 ±127 截断，但按帧合并后加速仍在
- 再改成**阻尼**（`DAMPING = 0.55`）：每个事件只走剩余距离的 55%，逐步收敛到目标位置

阻尼既压低了每帧位移（加速几乎不触发），又能收敛到屏幕边缘，不会出现"到不了边"。

可调：`DAMPING` 调小更慢（0.40），调大更跟手（0.70）。

### 4. 特殊键全部失效（回车 / 退格 / Esc / 方向键）

日志显示 Deskflow 客户端发来的特殊键 keysym 是 **`0xEF08`（退格）/ `0xEF0D`（回车）/ `0xEF1B`（Esc）**，
而不是标准 X11 的 `0xFFxx`。映射表只认 `0xFFxx`，于是全部 `usage = null` 被丢弃；
字母走 ASCII 分支不受影响，所以表现为"字母能打、回车退格不行"。

修复：`UhidKeyMap.usageFor` 入口把 `0xEF00..0xEFFF` 归一化为 `0xFFxx`，
顺带修好 Tab、方向键、Home/End、PageUp/PageDown、Delete、F1–F12。

### 5. 桥接支持多客户端

原来 `accept()` 后串行处理，应用长期占着连接，诊断客户端会卡死。
改为每个连接一个线程，方便边用边调试。

### 6. 不再抢输入法

`checkIMESetup()` 以前会在键盘弹出时把输入法切成内置虚拟键盘，HID 模式下这会破坏中文输入。
现在完全不自动切换，保持用户自己选的输入法。

### 7. 无障碍回退不再丢指针

桥接断开退回无障碍注入时，之前因为 `mousePointerVisible = false`（HID 模式下隐藏过）
导致所有移动被丢弃。现在检测到桥接消失会先重建指针。

### 8. UHID 控制连接与按键复位

UHID 桥接现在只接受一个控制连接，避免并发客户端争用共享键鼠状态；控制端断开时会发出鼠标按键、键盘按键及修饰键的全释放报告。Android 客户端必须读到 `READY` 才将桥接标记为已连接。
