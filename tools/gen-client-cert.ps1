<#
.SYNOPSIS
    生成平板端 TLS 客户端证书（Deskflow 双向 TLS 用）。

.DESCRIPTION
    本仓库不包含私钥。首次构建前必须先运行本脚本，它会生成：
        app/src/main/res/raw/deskflow_client_cert.pem
        app/src/main/res/raw/deskflow_client_key.pem
    并打印 SHA-256 指纹，需要把它追加到服务端的受信客户端列表：
        C:\ProgramData\Deskflow\tls\trusted-clients

.EXAMPLE
    pwsh -File tools/gen-client-cert.ps1 -CommonName dby-w09
#>
param(
    [string]$CommonName = "deskflow-android",
    [string]$OpenSsl = ""
)

$ErrorActionPreference = "Stop"

$repoRoot = Split-Path -Parent $PSScriptRoot
$rawDir = Join-Path $repoRoot "app/src/main/res/raw"
$certPath = Join-Path $rawDir "deskflow_client_cert.pem"
$keyPath = Join-Path $rawDir "deskflow_client_key.pem"

if (-not (Test-Path $rawDir)) {
    New-Item -ItemType Directory -Force -Path $rawDir | Out-Null
}

if (-not $OpenSsl) {
    $candidates = @(
        "C:\Software\code_ide\miniconda\Library\bin\openssl.exe",
        "C:\Program Files\Git\usr\bin\openssl.exe"
    )
    $OpenSsl = $candidates | Where-Object { Test-Path $_ } | Select-Object -First 1
    if (-not $OpenSsl) {
        $cmd = Get-Command openssl -ErrorAction SilentlyContinue
        if ($cmd) { $OpenSsl = $cmd.Source }
    }
}

if (-not $OpenSsl -or -not (Test-Path $OpenSsl)) {
    throw "找不到 openssl.exe，请用 -OpenSsl 指定路径"
}

& $OpenSsl req -x509 -newkey rsa:2048 -sha256 -nodes -days 3650 `
    -subj "/CN=$CommonName" -keyout $keyPath -out $certPath

Write-Host ""
Write-Host "已生成："
Write-Host "  $certPath"
Write-Host "  $keyPath"
Write-Host ""
Write-Host "证书指纹（把它加到服务端 trusted-clients）："
& $OpenSsl x509 -in $certPath -noout -fingerprint -sha256
