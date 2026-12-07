<#
.SYNOPSIS
    安装"自愈"计划任务：每 2 分钟检查 adb 与 UHID 桥接，坏了自动修。
    在【管理员 PowerShell】里运行一次即可。
#>
$ErrorActionPreference = 'Stop'
$scriptPath = Join-Path $PSScriptRoot 'ensure-input-pipeline.ps1'
$taskName = 'Deskflow Input Watchdog'

if (-not (Test-Path $scriptPath)) { throw "找不到 $scriptPath" }
$pwshExe = (Get-Command pwsh.exe).Source

$action = New-ScheduledTaskAction -Execute $pwshExe `
    -Argument ('-NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File "{0}"' -f $scriptPath) `
    -WorkingDirectory $PSScriptRoot

$trigger = New-ScheduledTaskTrigger -Once -At (Get-Date).AddMinutes(1) `
    -RepetitionInterval (New-TimeSpan -Minutes 2) `
    -RepetitionDuration (New-TimeSpan -Days 3650)

$principal = New-ScheduledTaskPrincipal -UserId "$env:USERDOMAIN\$env:USERNAME" -RunLevel Highest -LogonType Interactive
$settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries `
    -DontStopIfGoingOnBatteries -StartWhenAvailable -MultipleInstances IgnoreNew `
    -ExecutionTimeLimit (New-TimeSpan -Minutes 10)

Unregister-ScheduledTask -TaskName $taskName -Confirm:$false -ErrorAction SilentlyContinue
Register-ScheduledTask -TaskName $taskName -Action $action -Trigger $trigger `
    -Principal $principal -Settings $settings -Force | Out-Null

Write-Host "已安装：$taskName（每 2 分钟运行一次）"
Start-ScheduledTask -TaskName $taskName
Start-Sleep -Seconds 10
Get-ScheduledTaskInfo -TaskName $taskName | Select-Object LastRunTime,LastTaskResult,NextRunTime | Format-List
Write-Host "日志：C:\ProgramData\DeskflowInput\watchdog.log"
Get-Content 'C:\ProgramData\DeskflowInput\watchdog.log' -Tail 5 -ErrorAction SilentlyContinue
