$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
& (Join-Path $PSScriptRoot 'import-env.ps1') | Out-Null

$container = 'vc-backend-fault-' + [guid]::NewGuid().ToString('N').Substring(0, 12)
$access = 'faulttestroot'
$secret = [guid]::NewGuid().ToString('N')
$image = 'ghcr.io/projekt-manager-org/minio:RELEASE.2025-09-07T16-13-09Z'
$created = $false
try {
    $listener = [System.Net.Sockets.TcpListener]::new(
        [System.Net.IPAddress]::Loopback, 0)
    $listener.Start()
    $port = $listener.LocalEndpoint.Port
    $listener.Stop()
    & docker run -d --name $container -p "127.0.0.1:${port}:9000" `
        -e "MINIO_ROOT_USER=$access" -e "MINIO_ROOT_PASSWORD=$secret" `
        $image server /data --console-address ':9001' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not create dedicated MinIO container' }
    $created = $true

    $mapping = & docker port $container '9000/tcp'
    if ($LASTEXITCODE -ne 0 -or $mapping -notmatch "127\.0\.0\.1:$port") {
        throw 'Could not resolve dedicated MinIO port'
    }
    $env:MINIO_ENDPOINT = "http://127.0.0.1:$port"
    $env:MINIO_BUCKET = 'vc-backend-fault'
    $env:MINIO_ACCESS_KEY = $access
    $env:MINIO_SECRET_KEY = $secret
    $env:TEST_MINIO_CONTAINER = $container
    $env:AGENT_MODEL_URL = 'http://127.0.0.1:8092/v1/chat/completions'
    $env:AGENT_MODEL_NAME = 'backend-correctness-mock'
    $env:AGENT_API_KEY = 'local-test-only'
    $env:INFERENCE_URL = 'http://127.0.0.1:8099'
    $env:SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP = 'false'
    $env:APP_SCHEDULING_ENABLED = 'false'

    $maven = (Get-Command mvn.cmd -ErrorAction SilentlyContinue |
        Select-Object -First 1 -ExpandProperty Source)
    if (-not $maven) {
        $maven = Get-ChildItem -LiteralPath "$env:USERPROFILE\.m2\wrapper\dists" `
            -Recurse -Filter mvn.cmd -ErrorAction SilentlyContinue |
            Sort-Object FullName -Descending |
            Select-Object -First 1 -ExpandProperty FullName
    }
    if (-not $maven) { throw 'Maven not found' }
    Push-Location (Join-Path $root 'server')
    try {
        & $maven "-Dmaven.repo.local=$(Join-Path $root '.m2')" `
            '-Dtest=BackendMinioOutageIT' test
        if ($LASTEXITCODE -ne 0) { throw 'MinIO outage test failed' }
    } finally {
        Pop-Location
    }
} finally {
    if ($created) {
        & docker rm -f $container | Out-Null
    }
}
