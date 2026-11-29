param([ValidateSet('start', 'stop', 'restart')] [string]$Action = 'restart')

$ErrorActionPreference = 'Stop'
Remove-Item Env:SPEC_AGENT_TAVILY_API_KEY -ErrorAction SilentlyContinue
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..\..')).Path
$bench = Join-Path $root 'target\p5-bench-env'
$cfg = @{}
foreach ($line in Get-Content (Join-Path $bench 'p5.env')) {
    if ($line -and $line -notmatch '^#' -and $line.Contains('=')) {
        $k, $v = $line.Split('=', 2)
        $cfg[$k.Trim()] = $v.Trim()
    }
}
Get-CimInstance Win32_Process |
    Where-Object { $_.CommandLine -and (
        $_.CommandLine -match 'com\.shitulelv\.aicollab\.AiCollabBackendApplication' -or
        ($_.CommandLine -match 'ai-collab-backend' -and $_.Name -match 'java|mvn|cmd')) } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Start-Sleep -Seconds 2
if ($Action -eq 'stop') { return }

$environment = @{
    INTERNAL_AI_ED25519_PRIVATE_KEY = $cfg['INTERNAL_AI_ED25519_PRIVATE_KEY']
    INTERNAL_AI_ED25519_PUBLIC_KEYS = $cfg['INTERNAL_AI_ED25519_PUBLIC_KEYS']
    INTERNAL_AI_ED25519_KID = $cfg['INTERNAL_AI_ED25519_KID']
    SPRING_DATASOURCE_URL = 'jdbc:postgresql://127.0.0.1:26432/ai_collab'
    SPRING_DATASOURCE_USERNAME = 'ai_collab_app'
    SPRING_DATASOURCE_PASSWORD = $cfg['APP_DB_PASSWORD']
    SPRING_DATA_REDIS_HOST = '127.0.0.1'
    SPRING_DATA_REDIS_PORT = '26439'
    SPRING_DATA_REDIS_PASSWORD = $cfg['REDIS_PASSWORD']
    STORAGE_MINIO_ENDPOINT = 'http://127.0.0.1:29200'
    STORAGE_MINIO_ACCESS_KEY = $cfg['MINIO_ROOT_USER']
    STORAGE_MINIO_SECRET_KEY = $cfg['MINIO_ROOT_PASSWORD']
    SECURITY_JWT_SECRET = $cfg['JWT_SECRET']
    MODEL_CONFIG_MASTER_KEY = $cfg['MODEL_CONFIG_MASTER_KEY']
    AI_OUTBOUND_LOCAL_ALLOWED_TARGETS = '127.0.0.1:19092,127.0.0.1:11434'
    KNOWLEDGE_SEARCH_WORKER_BASE_URL = 'http://127.0.0.1:19102'
    AI_INDEX_WORKER_BASE_URL = 'http://127.0.0.1:19102'
    QUERY_PLAN_WORKER_BASE_URL = 'http://127.0.0.1:19102'
    PLANNING_ENABLED = 'true'
    PLANNING_DISPATCH_LEASE_DURATION = 'PT30S'
    PLANNING_DISPATCH_QUEUED_STALE_AFTER = '5s'
    PLANNING_DISPATCH_COMPENSATION_INTERVAL = '5s'
    PLANNING_DISPATCH_COMPENSATION_INITIAL_DELAY = '1s'
    PLANNING_DISPATCH_MAX_RECOVERIES = '5'
    SERVER_PORT = '18082'
    MANAGEMENT_SERVER_PORT = '18092'
    AGENT_ENABLED = 'true'
    DOCUMENT_MQ_ENABLED = 'false'
    MQ_ENABLED = 'false'
    DEMO_OWNER_USERNAME = 'p5admin'
    DEMO_OWNER_PASSWORD = $cfg['P5_ADMIN_PASSWORD']
}
$previous = @{}
foreach ($key in $environment.Keys) {
    $previous[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
    [Environment]::SetEnvironmentVariable($key, $environment[$key], 'Process')
}
try {
    $process = Start-Process -FilePath (Join-Path $root 'ai-collab-backend\mvnw.cmd') `
        -ArgumentList @('-B', '-ntp', 'spring-boot:run', '-Dspring-boot.run.profiles=local') `
        -WorkingDirectory (Join-Path $root 'ai-collab-backend') `
        -RedirectStandardOutput (Join-Path $bench 'logs\java-a.out.log') `
        -RedirectStandardError (Join-Path $bench 'logs\java-a.err.log') `
        -WindowStyle Hidden -PassThru
    Set-Content -Path (Join-Path $bench 'java-a.pid') -Value $process.Id
} finally {
    foreach ($key in $environment.Keys) {
        [Environment]::SetEnvironmentVariable($key, $previous[$key], 'Process')
    }
}
$deadline = (Get-Date).AddSeconds(240)
$ready = $false
while ((Get-Date) -lt $deadline) {
    try {
        $response = Invoke-WebRequest -UseBasicParsing http://127.0.0.1:18092/actuator/health -TimeoutSec 3
        $ready = $response.StatusCode -eq 200
    } catch { $ready = $false }
    if ($ready) { break }
    Start-Sleep -Seconds 2
}
if (-not $ready) { throw 'Java 未就绪' }
$log = Get-Content (Join-Path $bench 'logs\java-a.out.log') -Raw
if ($log -notmatch 'jdbc:postgresql://127\.0\.0\.1:26432/ai_collab') {
    throw 'Java 未连接 P5 隔离 JDBC，中止'
}
Write-Host "java ready pid=$($process.Id)"
