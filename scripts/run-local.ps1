$ErrorActionPreference = 'Stop'
$projectRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
& (Join-Path $PSScriptRoot 'import-env.ps1')

$maven = (Get-Command mvn.cmd -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty Source)
if (-not $maven) {
    $cache = Join-Path $env:USERPROFILE '.m2\wrapper\dists'
    $maven = Get-ChildItem -LiteralPath $cache -Recurse -Filter mvn.cmd -ErrorAction SilentlyContinue |
        Sort-Object FullName -Descending |
        Select-Object -First 1 -ExpandProperty FullName
}
if (-not $maven) { throw 'Maven was not found. Install Maven or provide mvn.cmd on PATH.' }

$repository = Join-Path $projectRoot '.m2'
Push-Location (Join-Path $projectRoot 'server')
try {
    & $maven "-Dmaven.repo.local=$repository" 'spring-boot:run'
    if ($LASTEXITCODE -ne 0) { throw "Maven exited with code $LASTEXITCODE" }
} finally {
    Pop-Location
}
