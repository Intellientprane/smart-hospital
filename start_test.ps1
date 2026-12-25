$ErrorActionPreference = 'Stop'
$backend = Join-Path $PSScriptRoot 'backend'
$jar = Join-Path $backend 'target\hospital-demo.jar'
$java = (Get-ChildItem 'D:\*\tools\jdk-21.0.13.1+2\bin\java.exe' -ErrorAction SilentlyContinue | Select-Object -First 1).FullName

if (-not $java) {
    Write-Host 'ERROR: JDK 21 not found under D:\*\tools\jdk-21.0.13.1+2\bin\java.exe'
    exit 1
}
if (-not (Test-Path -LiteralPath $jar)) {
    Write-Host 'ERROR: target\hospital-demo.jar not found.'
    exit 1
}

Set-Location -LiteralPath $backend
Write-Host 'Starting Smart Hospital on http://127.0.0.1:18085/'
Write-Host 'Keep this window open. The browser will open automatically.'
Write-Host 'If the browser does not open, enter the URL above manually.'
& $java '-Djava.awt.headless=false' '-Dhospital.openBrowser=true' -jar $jar --server.port=18085
if ($LASTEXITCODE -ne 0) {
    Write-Host 'Startup failed. Port 18085 may be in use, or Java 21 is unavailable.'
    exit 1
}