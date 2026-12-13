<#
.SYNOPSIS
    自愈脚本：保证 adb 能看见平板，并且 UHID 桥接在运行。

.DESCRIPTION
    换 USB 口、重插线、平板重启之后，Windows 可能把平板的 ADB 接口重新绑到通用 WinUSB 驱动上，
    导致 adb 枚举不到设备；同时 UHID 桥接进程也会随 adb 会话结束而消失。

    本脚本会：
      0. 平板既不在 USB 上、adb 也看不到时直接退出，不做任何改动
      1. 找到平板的 ADB 接口实例，缺 ADB 接口 GUID 就补上并重启该设备
      2. adb 看不到设备就重启 adb server
      3. 桥接没在跑就重新启动它

    设计为被计划任务在设备接入时调用（Kernel-PnP 事件触发），也可以手动执行。
#>
param(
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$Dex = "/data/local/tmp/uhid-bridge.dex",
    [string]$LogFile = "$env:ProgramData\DeskflowInput\watchdog.log"
)

$ErrorActionPreference = 'Continue'
$adbGuid = '{F72FE0D4-CBCB-407D-8814-9ED673D0DD6B}'
$tabletId = 'VID_12D1&PID_107D&MI_02'

function Write-Log([string]$message) {
    $line = "{0}  {1}" -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $message
    $dir = Split-Path -Parent $LogFile
    if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }
    Add-Content -Path $LogFile -Value $line -Encoding utf8
    Write-Host $line
}

# --- 0. 平板不在线就直接退出 ------------------------------------------------
# 计划任务在设备接入事件时调用。平板没插着时没必要去修 GUID 或重启 adb server，
# 以前每 2 分钟轮询时会把 adb server 反复杀掉重开，打断 scrcpy / Android Studio
# 等正在使用的 adb 会话。
# 只看平板的 ADB 接口（VID_12D1&PID_107D&MI_02）：接口不在、adb 也看不到设备时，
# 安静地以 0 退出（任务显示成功，不写日志）。只插着充电/只开 MTP 时不会去折腾 adb。
# 保留 adb 的兜底判断，这样走无线 adb 时自愈逻辑也还能正常工作。
# 设备接入事件常常早于接口枚举完成，所以这里最多等几秒，避免错过刚插上的平板。
$tabletOnUsb = $null
for ($i = 0; $i -lt 5 -and -not $tabletOnUsb; $i++) {
    $tabletOnUsb = Get-PnpDevice -PresentOnly -ErrorAction SilentlyContinue |
        Where-Object { $_.InstanceId -like "*$tabletId*" }
    if (-not $tabletOnUsb) { Start-Sleep -Seconds 1 }
}
if (-not $tabletOnUsb) {
    $adbSeesTablet = & $Adb devices 2>$null | Select-String -Pattern 'W3VBB|\bdevice\b'
    if (-not $adbSeesTablet) { exit 0 }
}

# --- 1. 修复 ADB 接口 GUID -------------------------------------------------
$fixed = $false
$enumBase = 'HKLM:\SYSTEM\CurrentControlSet\Enum\USB'
Get-ChildItem $enumBase -ErrorAction SilentlyContinue |
    Where-Object { $_.PSChildName -like "$tabletId*" } |
    ForEach-Object {
        $instance = $_.PSChildName
        Get-ChildItem $_.PSPath -ErrorAction SilentlyContinue | ForEach-Object {
            $dpPath = Join-Path $_.PSPath 'Device Parameters'
            if (-not (Test-Path $dpPath)) { return }
            $current = @((Get-ItemProperty $dpPath -ErrorAction SilentlyContinue).DeviceInterfaceGUIDs)
            if ($current -notcontains $adbGuid) {
                $new = @($current | Where-Object { $_ }) + $adbGuid
                Set-ItemProperty -Path $dpPath -Name 'DeviceInterfaceGUIDs' -Value $new -Type MultiString
                $hwid = "USB\$instance"
                Write-Log "patched GUID for $instance"
                & pnputil /restart-device $hwid | Out-Null
                $fixed = $true
            }
        }
    }
if ($fixed) { Start-Sleep -Seconds 3 }

# --- 2. 确保 adb 能看到设备 -------------------------------------------------
$devices = & $Adb devices 2>$null | Select-String -Pattern 'W3VBB|\bdevice\b'
if (-not $devices) {
    Write-Log 'adb does not see the tablet, restarting adb server'
    & $Adb kill-server 2>$null | Out-Null
    Start-Sleep -Seconds 1
    & $Adb start-server 2>$null | Out-Null
    Start-Sleep -Seconds 3
    $devices = & $Adb devices 2>$null | Select-String -Pattern 'W3VBB'
}
if (-not $devices) {
    Write-Log 'tablet still not visible to adb'
    exit 1
}

# --- 3. 确保 UHID 桥接在运行 ------------------------------------------------
# 刚插上时 adb 可能还没就绪，先等它回到 device 状态再查，避免误判成“dex 缺失”
if ((& $Adb get-state 2>$null) -ne 'device') { Start-Sleep -Seconds 2 }
$running = & $Adb shell "ps -A -o ARGS | grep UhidBridge | grep -v grep" 2>$null
if (-not $running) {
    $hasDex = & $Adb shell "ls $Dex 2>/dev/null" 2>$null
    if (-not $hasDex) {
        Start-Sleep -Seconds 2
        $hasDex = & $Adb shell "ls $Dex 2>/dev/null" 2>$null
    }
    if (-not $hasDex) {
        Write-Log 'bridge dex missing on device, run tools/uhid/build-and-start.ps1 once'
        exit 2
    }
    # 刚插上/刚重连时 adb 可能短暂不可用，桥接启动失败就重试
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    for ($attempt = 1; $attempt -le 3 -and -not $running; $attempt++) {
        if ($attempt -eq 1) {
            Write-Log 'bridge not running, starting it'
        } else {
            Write-Log "bridge not running yet, retrying (attempt $attempt)"
            Start-Sleep -Seconds 2
        }
        if ((& $Adb get-state 2>$null) -ne 'device') { Start-Sleep -Seconds 2 }
        # setsid 让桥接脱离 adb shell 会话，adb 重连不会把它一起杀掉
        & $Adb shell "setsid app_process -Djava.class.path=$Dex /data/local/tmp UhidBridge > /data/local/tmp/uhid-bridge.log 2>&1 < /dev/null &" 2>$null | Out-Null
        # 等到它真的开始监听（通常 1 秒内），比固定 sleep 4 秒快
        while ($sw.ElapsedMilliseconds -lt 12000 -and -not $running) {
            Start-Sleep -Milliseconds 400
            $tail = & $Adb shell "tail -n 10 /data/local/tmp/uhid-bridge.log" 2>$null
            if ($tail -match 'listening on 127\.0\.0\.1:24801') { $running = $true }
        }
        if (-not $running) {
            $running = & $Adb shell "ps -A -o ARGS | grep UhidBridge | grep -v grep" 2>$null
        }
    }
    if ($running) { Write-Log ('bridge started in ' + [int]$sw.ElapsedMilliseconds + 'ms') } else { Write-Log 'failed to start bridge' }
}

# --- 4. 确保无障碍服务已启用（否则客户端无法注入输入） ----------------------
# 平板重启/系统清理后这个开关会被关掉，客户端会卡在"需要权限"弹窗上。
$acc = ((& $Adb shell "settings get secure enabled_accessibility_services" 2>$null) -join '').Trim()
if ($acc -notmatch 'org\.tfv\.deskflow') {
    $comp = 'org.tfv.deskflow/.services.GlobalInputService'
    if ($acc -and $acc -ne 'null') { $new = $acc + ':' + $comp } else { $new = $comp }
    & $Adb shell "settings put secure enabled_accessibility_services $new" 2>$null | Out-Null
    & $Adb shell "settings put secure accessibility_enabled 1" 2>$null | Out-Null
    Write-Log 'enabled Deskflow accessibility service'
}

# --- 5. 客户端没在跑就拉起来 -------------------------------------------------
$appPid = ((& $Adb shell "pidof org.tfv.deskflow" 2>$null) -join '').Trim()
if (-not $appPid) {
    & $Adb shell "am start -n org.tfv.deskflow/.ui.activities.RootActivity" 2>$null | Out-Null
    Write-Log 'started Deskflow client'
}
