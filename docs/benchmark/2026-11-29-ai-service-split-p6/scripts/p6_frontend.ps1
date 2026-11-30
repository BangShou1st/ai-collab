<#
.SYNOPSIS
  启动 P6 隔离栈的前端 Vite（端口 5174），后端指向隔离栈实例 A。

.DESCRIPTION
  页面验收走 bsk（browser-skill）：``bsk open http://localhost:5174``。
  前端与后端分离在 5174 / 18094，避免与用户 dev 环境（5173 / 8080）冲突。
#>
param([ValidateSet('start', 'stop', 'restart')] [string]$Action = 'restart')

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..\..')).Path
$bench = Join-Path $root 'target\p6-bench-env'
New-Item -ItemType Directory -Force -Path (Join-Path $bench 'logs') | Out-Null
$pidFile = Join-Path $bench 'frontend.pid'
if (Test-Path $pidFile) {
    Stop-Process -Id (Get-Content $pidFile) -Force -ErrorAction SilentlyContinue
}
Get-CimInstance Win32_Process |
    Where-Object { $_.CommandLine -and $_.CommandLine -match 'vite.*5174' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Start-Sleep -Seconds 1
if ($Action -eq 'stop') { return }
$old = [Environment]::GetEnvironmentVariable('VITE_BACKEND_ORIGIN', 'Process')
[Environment]::SetEnvironmentVariable('VITE_BACKEND_ORIGIN', 'http://127.0.0.1:18094', 'Process')
try {
    $process = Start-Process -FilePath 'pnpm.cmd' `
        -ArgumentList @('dev', '--mode', 'development', '--host', 'localhost', '--port', '5174', '--strictPort') `
        -WorkingDirectory (Join-Path $root 'ai-collab-frontend') `
        -RedirectStandardOutput (Join-Path $bench 'logs\frontend.out.log') `
        -RedirectStandardError (Join-Path $bench 'logs\frontend.err.log') `
        -WindowStyle Hidden -PassThru
    Set-Content -Path $pidFile -Value $process.Id
} finally {
    [Environment]::SetEnvironmentVariable('VITE_BACKEND_ORIGIN', $old, 'Process')
}
$deadline = (Get-Date).AddSeconds(120)
while ((Get-Date) -lt $deadline) {
    try {
        $response = Invoke-WebRequest -UseBasicParsing http://localhost:5174 -TimeoutSec 3
        if ($response.StatusCode -eq 200) {
            Write-Host "frontend ready pid=$($process.Id) url=http://localhost:5174"
            return
        }
    } catch { }
    Start-Sleep -Seconds 2
}
throw 'frontend 未就绪'