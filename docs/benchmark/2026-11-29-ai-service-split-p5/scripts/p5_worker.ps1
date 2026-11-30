param([ValidateSet('start', 'stop', 'restart')] [string]$Action = 'restart')

$ErrorActionPreference = 'Stop'
Remove-Item Env:SPEC_AGENT_TAVILY_API_KEY -ErrorAction SilentlyContinue
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..\..')).Path
$bench = Join-Path $root 'target\p5-bench-env'
$logDir = Join-Path $bench 'logs'
$pidFile = Join-Path $bench 'worker.pid'
$cfg = @{}
foreach ($line in Get-Content (Join-Path $bench 'p5.env')) {
    if ($line -and $line -notmatch '^#' -and $line.Contains('=')) {
        $k, $v = $line.Split('=', 2)
        $cfg[$k.Trim()] = $v.Trim()
    }
}

if (Test-Path $pidFile) {
    $old = Get-Content $pidFile
    Stop-Process -Id $old -Force -ErrorAction SilentlyContinue
}
Get-CimInstance Win32_Process |
    Where-Object { $_.Name -eq 'python.exe' -and $_.CommandLine -match 'run_worker_selector' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Start-Sleep -Seconds 2
if ($Action -eq 'stop') { return }

$environment = @{
    REDIS_URL = "redis://:$($cfg['REDIS_PASSWORD'])@127.0.0.1:26439/0"
    JAVA_INTERNAL_BASE_URL = 'http://127.0.0.1:18082'
    AI_INDEX_DATABASE_URL = "postgresql://ai_worker:$($cfg['AI_WORKER_DB_PASSWORD'])@127.0.0.1:26432/ai_collab"
    AI_TASK_CONCURRENCY = '2'
    AI_WORKER_HOST = '127.0.0.1'
    AI_WORKER_PORT = '19102'
    AI_WORKER_PLANNING_JOB_DEADLINE_MS = '120000'
    AI_WORKER_ED25519_PUBLIC_KEYS = $cfg['INTERNAL_AI_ED25519_PUBLIC_KEYS']
    PYTHONUTF8 = '1'
    PYTHONIOENCODING = 'utf-8'
}
$previous = @{}
foreach ($key in $environment.Keys) {
    $previous[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
    [Environment]::SetEnvironmentVariable($key, $environment[$key], 'Process')
}
try {
    $process = Start-Process -FilePath (Join-Path $root 'ai-collab-ai-worker\.venv\Scripts\python.exe') `
        -ArgumentList @('run_worker_selector.py') `
        -WorkingDirectory (Join-Path $root 'ai-collab-ai-worker') `
        -RedirectStandardOutput (Join-Path $logDir 'worker.out.log') `
        -RedirectStandardError (Join-Path $logDir 'worker.err.log') `
        -WindowStyle Hidden -PassThru
    Set-Content -Path $pidFile -Value $process.Id
} finally {
    foreach ($key in $environment.Keys) {
        [Environment]::SetEnvironmentVariable($key, $previous[$key], 'Process')
    }
}
$deadline = (Get-Date).AddSeconds(90)
$ready = $false
while ((Get-Date) -lt $deadline) {
    try {
        $response = Invoke-WebRequest -UseBasicParsing http://127.0.0.1:19102/readyz -TimeoutSec 2
        $ready = $response.StatusCode -eq 200
    } catch { $ready = $false }
    if ($ready) { break }
    Start-Sleep -Seconds 2
}
if (-not $ready) { throw 'worker 未就绪' }
Write-Host "worker ready pid=$($process.Id)"
