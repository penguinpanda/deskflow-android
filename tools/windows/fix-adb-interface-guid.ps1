#Requires -RunAsAdministrator
$ErrorActionPreference='Stop'
chcp 65001 > $null

$adbGuid   = '{F72FE0D4-CBCB-407D-8814-9ED673D0DD6B}'
$deviceKey = 'HKLM:\SYSTEM\CurrentControlSet\Enum\USB\VID_12D1&PID_107D&MI_02\6&39B56AB1&5&0002\Device Parameters'

Write-Host '当前接口 GUID：' -ForegroundColor Cyan
$p = Get-ItemProperty -Path $deviceKey
$current = @($p.DeviceInterfaceGUIDs)
$current | ForEach-Object { "  $_" }

if ($current -notcontains $adbGuid) {
    $new = $current + $adbGuid
    Set-ItemProperty -Path $deviceKey -Name 'DeviceInterfaceGUIDs' -Value $new -Type MultiString
    Write-Host '已追加 ADB 接口 GUID' -ForegroundColor Green
} else {
    Write-Host 'ADB GUID 已存在，跳过' -ForegroundColor Yellow
}

Write-Host ''
Write-Host '重启设备以让 PnP 重新注册接口 ...' -ForegroundColor Cyan
pnputil /restart-device 'USB\VID_12D1&PID_107D&MI_02\6&39B56AB1&5&0002'
Start-Sleep -Seconds 5

Write-Host ''
Write-Host 'ADB GUID 下的设备：' -ForegroundColor Cyan
Get-ChildItem "HKLM:\SYSTEM\CurrentControlSet\Control\DeviceClasses\{f72fe0d4-cbcb-407d-8814-9ed673d0dd6b}" -ErrorAction SilentlyContinue |
    Select-Object -ExpandProperty PSChildName

Write-Host ''
Write-Host '重启 adb ...' -ForegroundColor Cyan
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
& $adb kill-server
Start-Sleep -Seconds 1
& $adb start-server
Start-Sleep -Seconds 4
& $adb devices -l

Write-Host ''
Read-Host '完成，按回车关闭'