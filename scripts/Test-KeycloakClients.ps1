#requires -Version 5.1
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$issuer = 'http://auth.imaginarybank.test:8180/realms/imaginary-bank'
$discovery = Invoke-RestMethod -Uri "$issuer/.well-known/openid-configuration"
if ($discovery.issuer -ne $issuer) { throw 'Issuer distinto del esperado' }
$jwks = Invoke-RestMethod -Uri $discovery.jwks_uri
if (-not @($jwks.keys | Where-Object { $_.kty -eq 'RSA' }).Count) { throw 'Falta JWKS RSA' }
Write-Host 'PASS discovery + JWKS' -ForegroundColor Green
function Decode-JwtPayload([string]$Jwt) {
    $data = $Jwt.Split('.')[1].Replace('-','+').Replace('_','/')
    $data += '=' * ((4 - $data.Length % 4) % 4)
    return ([Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($data)) | ConvertFrom-Json)
}
$files = @('identity-service.env','account-service.env','ledger-service.env','bff-service.env')
$bindings = (Get-Content (Join-Path $root 'infra/local/keycloak/config/imaginary-bank-m2m.json') -Raw | ConvertFrom-Json).defaultScopesByClient
$allScopes = @($bindings.PSObject.Properties | ForEach-Object { $_.Value })
foreach ($file in $files) {
    $path = Join-Path $root "infra\local\keycloak\generated\$file"
    if (-not (Test-Path $path)) { throw "Falta: $path" }
    $vars = @{}
    foreach ($line in (Get-Content $path)) {
        if ($line -match '^([^#=]+)=(.*)$') { $vars[$Matches[1]]=$Matches[2] }
    }
    $id = $vars.Keys | Where-Object { $_ -match '_CLIENT_ID$' } | Select-Object -First 1
    $secret = $vars.Keys | Where-Object { $_ -match '_CLIENT_SECRET$' } | Select-Object -First 1
    $resp = Invoke-RestMethod -Method Post -Uri $discovery.token_endpoint -ContentType 'application/x-www-form-urlencoded' -Body @{
        grant_type='client_credentials'; client_id=$vars[$id]; client_secret=$vars[$secret]
    }
    $payload = Decode-JwtPayload $resp.access_token
    if ($payload.iss -ne $issuer -or @($payload.aud) -notcontains 'imaginary-bank-api') { throw "Token M2M con iss/aud invalido: $file" }
    if ($payload.typ -cne 'Bearer' -or $payload.azp -cne $vars[$id] -or
        $payload.preferred_username -cne ("service-account-" + $vars[$id]) -or
        [string]::IsNullOrWhiteSpace([string]$payload.sub) -or
        $null -eq $payload.exp -or [long]$payload.exp -le [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()) {
        throw "Unexpected service access-token profile: $file"
    }
    if (@($payload.amr | Where-Object { $_ -in @('pwd','otp','mfa') }).Count -gt 0) { throw "Unexpected user MFA in service token: $file" }
    $required = @($bindings.PSObject.Properties[$vars[$id]].Value)
    $actualScopes = @(([string]$payload.scope) -split ' +')
    if (@($required | Where-Object { $actualScopes -cnotcontains $_ }).Count -gt 0) { throw "Missing M2M scope: $file" }
    if (@($allScopes | Where-Object { $required -cnotcontains $_ -and $actualScopes -ccontains $_ }).Count -gt 0) { throw "Unexpected M2M scope: $file" }
    if ($file -eq 'bff-service.env' -and @($payload.aud) -cnotcontains 'imaginary-bank-identity-api') { throw 'BFF target audience missing' }
    Write-Host "PASS client_credentials / aud: $($vars[$id])" -ForegroundColor Green
}
Write-Host 'NOTA: token emitido no equivale a permisos gRPC; validar scopes, M2M y Cedar separadamente.' -ForegroundColor Yellow
