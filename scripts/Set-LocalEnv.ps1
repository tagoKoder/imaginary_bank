#requires -Version 5.1
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$ledgerFile = Join-Path $root 'micro/ledger/.env'
$bffFile = Join-Path $root 'bff/.env'
foreach ($file in @($ledgerFile,$bffFile)) { if (!(Test-Path $file)) { throw "Falta: $file" } }
function Upsert([string]$file,[string]$key,[string]$value) {
    $lines = @(Get-Content -LiteralPath $file)
    $found = $false
    $new = foreach($line in $lines) {
        if ($line -match ('^'+[regex]::Escape($key)+'=')) { if (!$found) { "$key=$value"; $found=$true } }
        else { $line }
    }
    if (!$found) { $new += "$key=$value" }
    [System.IO.File]::WriteAllLines($file,[string[]]$new,(New-Object System.Text.UTF8Encoding($false)))
}
$ts = Get-Date -Format 'yyyyMMdd-HHmmss'
Copy-Item $ledgerFile "$ledgerFile.backup-$ts"
Copy-Item $bffFile "$bffFile.backup-$ts"
$issuer = 'http://auth.imaginarybank.test:8180/realms/imaginary-bank'
@{
 'JWT_ISSUER'=$issuer;
 'JWT_AUDIENCE'='imaginary-bank-api';
 'JWT_JWKS_URL'="$issuer/protocol/openid-connect/certs";
 'AUTHZ_MODE'='cedar';
 'CEDAR_PDP_URL'='http://cedar-pdp:8088';
 'AWS_ENDPOINT_OVERRIDE'='http://localstack:4566';
 'LEDGER_SYSTEM_CREDIT_CLIENT_IDS'='';
 'LEDGER_SYSTEM_CREDIT_SCOPE'=''
}.GetEnumerator() | ForEach-Object { Upsert $ledgerFile $_.Key $_.Value }
@{
 'HTTP_ADDR'=':8080'; 'ENV'='local'; 'IDENTITY_GRPC_ADDR'='identity:9091';
 'ACCOUNT_GRPC_ADDR'='account:9092';'LEDGER_GRPC_ADDR'='ledger:9093';
 'COOKIE_SECURE'='false';'COOKIE_SAMESITE'='lax';'GRPC_USE_TLS'='false';
 'REDIS_ENABLED'='true';'REDIS_ADDR'='redis:6379'
}.GetEnumerator() | ForEach-Object { Upsert $bffFile $_.Key $_.Value }
$csrf = (Get-Content $bffFile | Where-Object { $_ -match '^CSRF_SECRET=' } | Select-Object -First 1)
if (!$csrf -or $csrf -match 'REEMPLAZAR|=$') {
    $bytes = New-Object byte[] 32
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
    Upsert $bffFile 'CSRF_SECRET' ([Convert]::ToBase64String($bytes))
}
Write-Host 'Variables local actualizadas. Secretos no impresos. Se preservan backups.' -ForegroundColor Green
