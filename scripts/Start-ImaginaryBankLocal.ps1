#requires -Version 5.1
<#
.SYNOPSIS
  Starts the existing local stack without deleting volumes.
.PARAMETER EnablePayments
  Explicit opt-in; default false. No authz bypass.
.PARAMETER InitializeSecurity
  Generate missing Keycloak/PDP local credentials only when safe.
.PARAMETER SyncRealm
  Reapply declarative clients/MFA (interactive admin password, no user deletion).
.PARAMETER Build
  Rebuild app/PDP images; requires GitHub Packages token for Java.
.PARAMETER S3Alias
  Include optional S3 host alias overlay (only if already used with KYC).
#>
[CmdletBinding()]
param([switch]$EnablePayments,[switch]$InitializeSecurity,[switch]$SyncRealm,[switch]$Build,[switch]$S3Alias)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$prevPayment = [Environment]::GetEnvironmentVariable('PAYMENT_EXECUTION_ENABLED','Process')
$prevToken = [Environment]::GetEnvironmentVariable('GITHUB_PACKAGES_TOKEN','Process')
function Invoke-Compose {
    param([string[]]$Files,[string[]]$Arguments)
    & docker compose @Files @Arguments
    if ($LASTEXITCODE -ne 0) { throw "Docker Compose failed: $($Arguments[0])" }
}
function Assert-Required([string[]]$Paths) {
    foreach ($path in $Paths) {
        if (-not (Test-Path -LiteralPath (Join-Path $root $path) -PathType Leaf)) { throw "Missing required file: $path" }
    }
}
Push-Location $root
try {
    $env:PAYMENT_EXECUTION_ENABLED = if ($EnablePayments) { 'true' } else { 'false' }
    # App .env files are never rewritten by this script.
    Assert-Required @('micro/identity/.env','micro/account/.env','micro/ledger/.env','bff/.env','.secrets/maven-settings.xml','infra/local/keycloak/realm/imaginary-bank-realm.json','infra/local/keycloak/config/imaginary-bank-mfa.json','infra/authz/cedar/policies/bank.cedar','infra/authz/cedar/policies/schema.json','infra/local/localstack/init/90-phase4-resources.sh','infra/local/localstack/init/99-kyc-cors.sh')
    # Before building, ask without echo and only for the process lifetime.
    if ($Build -and [string]::IsNullOrWhiteSpace($env:GITHUB_PACKAGES_TOKEN)) {
        $secret = Read-Host 'GitHub Packages token (read-only)' -AsSecureString
        $ptr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secret)
        try { $env:GITHUB_PACKAGES_TOKEN = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr) }
        finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr) }
    }
    $db = Test-Path 'infra/local/keycloak/keycloak-db.env'
    $kc = Test-Path 'infra/local/keycloak/keycloak.env'
    if ($db -ne $kc) { throw 'Partial Keycloak env configuration. Restore missing original file; do not regenerate existing DB credentials.' }
    if (-not $db) {
        if (-not $InitializeSecurity) { throw 'Missing Keycloak env files; use -InitializeSecurity only for a fresh local install.' }
        $existingVolumes = @(& docker volume ls --format '{{.Name}}')
        if ($LASTEXITCODE -ne 0) { throw 'Cannot inspect local Docker volumes' }
        if ($existingVolumes -contains 'microservice-workspace_keycloak-pgdata') { throw 'Keycloak volume exists; restore original credentials instead of generating new ones.' }
        & "$PSScriptRoot/Initialize-KeycloakLocal.ps1"
    }
    if (-not (Test-Path 'infra/authz/local-pdp/.env')) {
        if (-not $InitializeSecurity) { throw 'Missing PDP env; use -InitializeSecurity only for fresh setup.' }
        & "$PSScriptRoot/Initialize-CedarLocal.ps1"
    }
    # Host discovery must resolve to loopback; internal Docker alias is separate.
    $addresses = @([Net.Dns]::GetHostAddresses('auth.imaginarybank.test') | ForEach-Object { $_.IPAddressToString })
    if ($addresses -notcontains '127.0.0.1' -or @($addresses | Where-Object { $_ -notin @('127.0.0.1','::1') }).Count -gt 0) {
        throw 'Configure Windows hosts: 127.0.0.1 auth.imaginarybank.test'
    }
    # Infrastructure-only composition avoids needing generated service env files before Keycloak sync.
    $infra = @(& "$PSScriptRoot/Get-LocalComposeArgs.ps1" -InfrastructureOnly)
    $all = @(& "$PSScriptRoot/Get-LocalComposeArgs.ps1" -S3Alias:$S3Alias)
    Invoke-Compose $infra @('config','--quiet')
    Write-Host '[1/5] Starting data, mail and security services'
    $infraUp = @('up','-d','--wait','--wait-timeout','240')
    if ($Build) { $infraUp += '--build' }
    $infraUp += @('postgres','redis','localstack','mailpit','keycloak-db','keycloak','cedar-pdp')
    Invoke-Compose $infra $infraUp

    Write-Host '[2/5] Verify LocalStack resources and configure ledger event routing'
    $deadline = (Get-Date).AddSeconds(180)
    do {
        $ready = $null
        try { $ready = Invoke-RestMethod 'http://127.0.0.1:4566/_localstack/init/ready' -TimeoutSec 5 } catch {}
        if ($ready -and $ready.completed -eq $true) { break }
        Start-Sleep -Seconds 3
    } while ((Get-Date) -lt $deadline)
    if (-not $ready -or $ready.completed -ne $true) { throw 'LocalStack READY hooks did not complete. Inspect localstack logs.' }
    if (@($ready.scripts | Where-Object { $_.state -ne 'SUCCESSFUL' }).Count -gt 0) { throw 'LocalStack READY hook failed. Inspect scripts and logs; do not delete volumes.' }
    & "$PSScriptRoot/Configure-LocalLedgerEvents.ps1" -ComposeArgs $infra
    & "$PSScriptRoot/Test-LocalStackResources.ps1" -ComposeArgs $infra

    Write-Host '[3/5] Verify OIDC and synchronize realm if requested or generated files missing'
    $generated = @('identity-service.env','account-service.env','ledger-service.env') | ForEach-Object { "infra/local/keycloak/generated/$_" }
    $missing = @($generated | Where-Object { -not (Test-Path -LiteralPath $_ -PathType Leaf) })
    if ($SyncRealm -or $missing.Count -gt 0) { & "$PSScriptRoot/Sync-KeycloakRealm.ps1" }
    Assert-Required $generated
    & "$PSScriptRoot/Test-KeycloakClients.ps1"
    & "$PSScriptRoot/Test-CedarPolicies.ps1"

    Write-Host '[4/5] Validate complete application composition'
    Invoke-Compose $all @('config','--quiet')
    Write-Host '[5/5] Start application services (Flyway must complete before Ledger)'
    $up = @('up','-d','--wait','--wait-timeout','300')
    if ($Build) { $up += '--build' }
    $up += @('identity','account','ledger','bff')
    Invoke-Compose $all $up
    & "$PSScriptRoot/Test-ImaginaryBankLocal.ps1" -S3Alias:$S3Alias -ExpectedPayments:$EnablePayments -SkipPolicyAndOidc
    Write-Host "PASS local stack; payment execution=$env:PAYMENT_EXECUTION_ENABLED" -ForegroundColor Green
    Write-Host 'Frontend remains a separate Angular process at http://localhost:4200.'
} finally {
    [Environment]::SetEnvironmentVariable('PAYMENT_EXECUTION_ENABLED',$prevPayment,'Process')
    [Environment]::SetEnvironmentVariable('GITHUB_PACKAGES_TOKEN',$prevToken,'Process')
    Pop-Location
}
