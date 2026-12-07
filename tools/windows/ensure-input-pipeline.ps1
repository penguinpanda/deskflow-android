<#
.SYNOPSIS
    自愈脚本：保证 adb 能看见平板，并且 UHID 桥接在运行。

.DESCRIPTION
    换 USB 口、重插线、平板重启之后，Windows 可能把平板的 ADB 接口重新绑到通用 WinUSB 驱动上，
    导致 adb 枚举不到设备；同时 UHID 桥接进程也会随 adb 会话结束而消失。

    本脚本会：
      1. 找到平板的 ADB 接口实例，缺 ADB 接口 GUID 就补上并重启该设备
      2. adb 看不到设备就重启 adb server
      3. 桥接没在跑就重新启动它

    设计为被计划任务每 2 分钟调用一次，也可以手动执行。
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
$running = & $Adb shell "ps -A -o ARGS | grep UhidBridge | grep -v grep" 2>$null
if (-not $running) {
    $hasDex = & $Adb shell "ls $Dex 2>/dev/null" 2>$null
    if (-not $hasDex) {
        Write-Log 'bridge dex missing on device, run tools/uhid/build-and-start.ps1 once'
        exit 2
    }
    Write-Log 'bridge not running, starting it'
    & $Adb shell "nohup app_process -Djava.class.path=$Dex /data/local/tmp UhidBridge > /data/local/tmp/uhid-bridge.log 2>&1 &" | Out-Null
    Start-Sleep -Seconds 4
    $running = & $Adb shell "ps -A -o ARGS | grep UhidBridge | grep -v grep" 2>$null
    if ($running) { Write-Log 'bridge started' } else { Write-Log 'failed to start bridge' }
}
