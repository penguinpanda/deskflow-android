<#
.SYNOPSIS
    构建并启动 UHID 虚拟键盘/鼠标桥接。

.DESCRIPTION
    在平板上以 shell 身份运行一个 app_process，并在 /dev/uhid 上创建一个虚拟 USB
    鼠标 + 键盘。Deskflow 客户端检测到 127.0.0.1:24801 后，会把输入事件转发给它，
    于是指针、拖拽、滚轮、键盘全部变成 Android 原生输入行为。

    使用 -StylusProbe 时额外创建一个独立的虚拟手写笔 Digitizer。默认关闭，关闭时
    完全保留当前鼠标 + 键盘行为。探针模式只验证绝对定位、悬停和按压，不承诺滚轮。

    平板每次重启后需要重新执行一次本脚本。桥接用 setsid 脱离 adb shell 会话启动，
    拔线、adb 重连都不会被一起杀掉，插上就能直接用。

.EXAMPLE
    pwsh -File tools/uhid/build-and-start.ps1

.EXAMPLE
    pwsh -File tools/uhid/build-and-start.ps1 -StylusProbe
#>
param(
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$JavaHome = "C:\Program Files\Microsoft\jdk-17.0.7.7-hotspot",
    [string]$D8 = "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\d8.bat",
    [switch]$StylusProbe
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$srcDir = Join-Path $root "tools/uhid"
$outDir = Join-Path $env:TEMP "uhid-bridge-out"
$dexDir = Join-Path $env:TEMP "uhid-bridge-dex"

New-Item -ItemType Directory -Force -Path $outDir, $dexDir | Out-Null
Get-ChildItem $outDir -Filter *.class -ErrorAction SilentlyContinue | Remove-Item -Force
Get-ChildItem $dexDir -Filter *.dex -ErrorAction SilentlyContinue | Remove-Item -Force

Write-Host "编译 UhidBridge.java ..."
& "$JavaHome\bin\javac.exe" -d $outDir (Join-Path $srcDir "UhidBridge.java")

Write-Host "打包成 dex ..."
$classes = (Get-ChildItem "$outDir\*.class").FullName
& $D8 --output $dexDir $classes

Write-Host "推送到平板 ..."
& $Adb push (Join-Path $dexDir "classes.dex") /data/local/tmp/uhid-bridge.dex | Out-Null

Write-Host "停止旧的桥接进程 ..."
$ps = & $Adb shell "ps -A -o PID,ARGS"
foreach ($line in $ps) {
    if ($line -match "UhidBridge|StylusProbe") {
        $pidValue = ($line.Trim() -split "\s+")[0]
        if ($pidValue -match "^\d+$") { & $Adb shell "kill -9 $pidValue" | Out-Null }
    }
}
Start-Sleep -Seconds 1

Write-Host "关闭幻影进程清理（否则桥接会被系统杀掉）..."
& $Adb shell "settings put global settings_enable_monitor_phantom_procs false" | Out-Null

Write-Host "启动桥接 ..."
& $Adb shell "rm -f /data/local/tmp/uhid-bridge.log"
$bridgeArgs = if ($StylusProbe) { " --stylus-probe" } else { "" }
& $Adb shell "setsid app_process -Djava.class.path=/data/local/tmp/uhid-bridge.dex /data/local/tmp UhidBridge$bridgeArgs > /data/local/tmp/uhid-bridge.log 2>&1 < /dev/null &"
Start-Sleep -Seconds 5

& $Adb shell "cat /data/local/tmp/uhid-bridge.log"
Write-Host ""
if ($StylusProbe) {
    Write-Host "A 探针已启用。分别验证 hover_cursor、absolute_click、native_drag；"
    Write-Host "滚轮和无障碍回退仍属于 C 方案，不是本探针的通过条件。"
    Write-Host "设备能力检查：adb shell getevent -lp | grep -A20 'Deskflow Virtual Stylus'"
}
Write-Host "提示：现在平板默认输入法建议用系统自带的（中文输入正常），"
Write-Host "      因为按键走的是系统级 HID，不再需要 Deskflow 虚拟键盘。"
