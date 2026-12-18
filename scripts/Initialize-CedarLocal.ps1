$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$path = Join-Path $root "infra\authz\local-pdp\.env"
if (Test-Path $path) { throw "PDP .env exists; refusing to overwrite a deployed shared key" }
$bytes = New-Object byte[] 48
$rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
$key = [Convert]::ToBase64String($bytes)
Set-Content -Path $path -Encoding ascii -Value "PDP_SHARED_KEY=$key"
Write-Host "PDP local secret stored: $path (do not commit or print it)"
