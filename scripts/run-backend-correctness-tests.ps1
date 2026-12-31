param([switch]$All)

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
& (Join-Path $PSScriptRoot 'import-env.ps1') | Out-Null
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
    if ($All) {
        & $maven "-Dmaven.repo.local=$(Join-Path $root '.m2')" test
    } else {
        & $maven "-Dmaven.repo.local=$(Join-Path $root '.m2')" `
            '-Dtest=FailedOriginalCleanupIT,MediaWorkerCleanupTest,BackendReviewRecoveryIT,BackendWorkerCrashIT,BackendRabbitDuplicateIT,BackendHumanPublicationIT,BackendHumanConcurrentIT,ReviewTaskServiceTest,HumanReviewServiceTest' test
    }
    if ($LASTEXITCODE -ne 0) { throw "Maven tests exited with code $LASTEXITCODE" }
} finally {
    Pop-Location
}
