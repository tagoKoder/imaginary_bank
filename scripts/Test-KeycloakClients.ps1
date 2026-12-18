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
$files = @('identity-service.env','account-service.env','ledger-service.env')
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
    if (@($payload.amr | Where-Object { $_ -in @('pwd','otp','mfa') }).Count -gt 0) { throw "Unexpected user MFA in service token: $file" }
    Write-Host "PASS client_credentials / aud: $($vars[$id])" -ForegroundColor Green
}
Write-Host 'NOTA: token emitido no equivale a permisos gRPC; validar scopes, M2M y Cedar separadamente.' -ForegroundColor Yellow
