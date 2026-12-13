<#
.SYNOPSIS
    安装"自愈"计划任务：设备接入时（Kernel-PnP 事件）检查 adb 与 UHID 桥接，坏了自动修。
    在【管理员 PowerShell】里运行一次即可。
#>
$ErrorActionPreference = 'Stop'
$scriptPath = Join-Path $PSScriptRoot 'ensure-input-pipeline.ps1'
$launcher   = Join-Path $PSScriptRoot 'run-hidden.vbs'
$taskName = 'Deskflow Input Watchdog'

if (-not (Test-Path $scriptPath)) { throw "找不到 $scriptPath" }
if (-not (Test-Path $launcher))   { throw "找不到 $launcher" }

# 用 wscript.exe（GUI 子系统）跑 run-hidden.vbs，再由它用 SW_HIDE 启动 pwsh。
# 这样控制台窗口从一开始就不会被创建；直接跑 pwsh -WindowStyle Hidden 会先闪一下再隐藏。
$action = New-ScheduledTaskAction -Execute "$env:SystemRoot\System32\wscript.exe" `
    -Argument ('//nologo "{0}"' -f $launcher) `
    -WorkingDirectory $PSScriptRoot

# 唯一触发：设备到达事件（Kernel-PnP/Device Management，EventID 1010），插上平板 1 秒内跑一次。
# 订阅按平板复合设备的实例 ID（VID/PID/序列号）精确匹配，换 USB 口也不受影响。
# 不做定时轮询：平时任务根本不运行，开销为零。
$dev = Get-PnpDevice -PresentOnly -ErrorAction SilentlyContinue |
    Where-Object { $_.InstanceId -like 'USB\VID_12D1&PID_107D\*' -and $_.InstanceId -notlike '*&MI_*' } |
    Select-Object -First 1
if (-not $dev) { throw '找不到平板：请先插上平板再运行安装器（需要 VID_12D1&PID_107D 复合设备）' }
$devIdXml = $dev.InstanceId -replace '&','&amp;'
$sub = '<QueryList><Query Id="0" Path="Microsoft-Windows-Kernel-PnP/Device Management"><Select Path="Microsoft-Windows-Kernel-PnP/Device Management">*[System[Provider[@Name=''Microsoft-Windows-Kernel-PnP''] and EventID=1010]] and *[EventData[Data[@Name=''DeviceInstanceId'']=' + "'" + $devIdXml + "'" + ']]</Select></Query></QueryList>'
$evtClass = Get-CimClass -ClassName MSFT_TaskEventTrigger -Namespace Root/Microsoft/Windows/TaskScheduler
$evtTrigger = New-CimInstance -CimClass $evtClass -ClientOnly
$evtTrigger.Enabled = $true
$evtTrigger.Subscription = $sub

$principal = New-ScheduledTaskPrincipal -UserId "$env:USERDOMAIN\$env:USERNAME" -RunLevel Highest -LogonType Interactive
$settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries `
    -DontStopIfGoingOnBatteries -StartWhenAvailable -MultipleInstances IgnoreNew `
    -ExecutionTimeLimit (New-TimeSpan -Minutes 10)

Unregister-ScheduledTask -TaskName $taskName -Confirm:$false -ErrorAction SilentlyContinue
Register-ScheduledTask -TaskName $taskName -Action $action -Trigger @($evtTrigger) `
    -Principal $principal -Settings $settings -Force | Out-Null

Write-Host "已安装：$taskName（仅在设备接入事件时触发）"
Start-ScheduledTask -TaskName $taskName
Start-Sleep -Seconds 10
Get-ScheduledTaskInfo -TaskName $taskName | Select-Object LastRunTime,LastTaskResult,NextRunTime | Format-List
Write-Host "日志：C:\ProgramData\DeskflowInput\watchdog.log"
Get-Content 'C:\ProgramData\DeskflowInput\watchdog.log' -Tail 5 -ErrorAction SilentlyContinue
