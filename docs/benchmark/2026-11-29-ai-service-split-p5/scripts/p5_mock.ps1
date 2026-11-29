param([ValidateSet('start', 'stop', 'restart')] [string]$Action = 'restart')

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..\..')).Path
$bench = Join-Path $root 'target\p5-bench-env'
$pidFile = Join-Path $bench 'mock-llm.pid'
if (Test-Path $pidFile) {
    Stop-Process -Id (Get-Content $pidFile) -Force -ErrorAction SilentlyContinue
}
Get-CimInstance Win32_Process |
    Where-Object { $_.Name -eq 'python.exe' -and $_.CommandLine -match 'run_mock\.py|p5_mock_llm' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Start-Sleep -Seconds 2
if ($Action -eq 'stop') { return }
$oldPort = [Environment]::GetEnvironmentVariable('P5_MOCK_PORT', 'Process')
$oldDelay = [Environment]::GetEnvironmentVariable('P5_MOCK_DELAY_MS', 'Process')
[Environment]::SetEnvironmentVariable('P5_MOCK_PORT', '19092', 'Process')
[Environment]::SetEnvironmentVariable('P5_MOCK_DELAY_MS', '150', 'Process')
try {
    $process = Start-Process -FilePath (Join-Path $root 'ai-collab-ai-worker\.venv\Scripts\python.exe') `
        -ArgumentList @((Join-Path $PSScriptRoot 'run_mock.py')) `
        -WorkingDirectory (Join-Path $root 'ai-collab-ai-worker') `
        -RedirectStandardOutput (Join-Path $bench 'logs\mock-llm.out.log') `
        -RedirectStandardError (Join-Path $bench 'logs\mock-llm.err.log') `
        -WindowStyle Hidden -PassThru
} finally {
    [Environment]::SetEnvironmentVariable('P5_MOCK_PORT', $oldPort, 'Process')
    [Environment]::SetEnvironmentVariable('P5_MOCK_DELAY_MS', $oldDelay, 'Process')
}
Set-Content -Path $pidFile -Value $process.Id
$deadline = (Get-Date).AddSeconds(30)
while ((Get-Date) -lt $deadline) {
    try {
        $response = Invoke-WebRequest -UseBasicParsing http://127.0.0.1:19092/healthz -TimeoutSec 2
        if ($response.StatusCode -eq 200) {
            Write-Host "mock ready pid=$($process.Id)"
            return
        }
    } catch { }
    Start-Sleep -Seconds 1
}
throw 'mock LLM 未就绪'
