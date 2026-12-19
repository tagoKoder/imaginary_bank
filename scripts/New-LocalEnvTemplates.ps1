#requires -Version 5.1
# Export variable names only. Never leaks or copies values. Does not overwrite existing templates.
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
foreach ($relative in @('micro/identity/.env','micro/account/.env','micro/ledger/.env','bff/.env')) {
    $path = Join-Path $root $relative
    if (-not (Test-Path -LiteralPath $path)) { throw "Missing: $relative" }
    $target = "$path.example"
    if (Test-Path -LiteralPath $target) { Write-Host "PRESERVED $relative.example"; continue }
    $keys = @(Get-Content -LiteralPath $path | ForEach-Object {
        if ($_ -match '^\s*(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=') { $Matches[1] }
    } | Sort-Object -Unique)
    if (-not $keys.Count) { throw "No dotenv keys recognized: $relative" }
    $lines = @('# Fill local values privately; no real passwords, tokens or credentials here.') + @($keys | ForEach-Object { "$_=" })
    [IO.File]::WriteAllLines($target,[string[]]$lines,(New-Object System.Text.UTF8Encoding($false)))
    Write-Host "CREATED $relative.example ($($keys.Count) keys)"
}
