$ErrorActionPreference = "Stop"

$projectRoot = Split-Path -Parent $PSScriptRoot

$configDir = Join-Path $projectRoot "infra\local\keycloak"

New-Item -ItemType Directory -Force `
    -Path $configDir | Out-Null

function New-SecurePassword {
    $bytes = New-Object byte[] 32

    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()

    try {
        $rng.GetBytes($bytes)
    }
    finally {
        $rng.Dispose()
    }

    return [Convert]::ToBase64String($bytes)
}

$dbEnvPath = Join-Path $configDir "keycloak-db.env"
$kcEnvPath = Join-Path $configDir "keycloak.env"

if ((Test-Path $dbEnvPath) -or (Test-Path $kcEnvPath)) {
    throw "Ya existe una configuracion Keycloak. No se sobrescribira."
}

$dbPassword = New-SecurePassword
$adminPassword = New-SecurePassword

$dbEnv = @"
POSTGRES_DB=keycloak
POSTGRES_USER=keycloak
POSTGRES_PASSWORD=$dbPassword
"@

$kcEnv = @"
KC_DB_USERNAME=keycloak
KC_DB_PASSWORD=$dbPassword
KC_BOOTSTRAP_ADMIN_USERNAME=bankadmin
KC_BOOTSTRAP_ADMIN_PASSWORD=$adminPassword
"@

try {
    Set-Content `
        -Path $dbEnvPath `
        -Value $dbEnv `
        -Encoding ASCII `
        -NoNewline

    Set-Content `
        -Path $kcEnvPath `
        -Value $kcEnv `
        -Encoding ASCII `
        -NoNewline
}
catch {
    Remove-Item $dbEnvPath, $kcEnvPath `
        -Force -ErrorAction SilentlyContinue

    throw
}

Write-Host ""
Write-Host "Configuracion Keycloak creada." -ForegroundColor Green
Write-Host ""
Write-Host "Administrador: bankadmin"
Write-Host "Password: stored in the ignored keycloak.env file (read privately)."
Write-Host ""
Write-Host "Guarda esta contrasena en un gestor de contrasenas."
Write-Host "Los archivos generados no deben subirse a Git."
