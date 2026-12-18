#requires -Version 5.1
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$required = @(
 'infra/local/keycloak/generated/ledger-service.env',
 'infra/authz/local-pdp/.env',
 'micro/ledger/internal/infra/security/jwt/validator.go',
 'micro/ledger/internal/infra/security/cedar/client.go',
 'micro/ledger/internal/infra/security/grpc/authz_interceptor.go',
 'compose.ledger-local.yaml',
 'compose.bff-local.yaml',
 'bff/Dockerfile'
)
$missing = @()
foreach ($p in $required) {
 if (Test-Path (Join-Path $root $p)) { Write-Host "PASS file: $p" -ForegroundColor Green }
 else { Write-Host "MISSING: $p" -ForegroundColor Yellow; $missing += $p }
}
$dc = @('-f','docker-compose.yml','-f','compose.keycloak.yaml','-f','compose.cedar.yaml','-f','compose.phase3-account.yaml','-f','compose.ledger-local.yaml','-f','compose.bff-local.yaml')
if ($missing.Count -eq 0) {
  & docker compose @dc config --quiet
  if ($LASTEXITCODE -ne 0) { throw 'FAIL: Docker Compose config' }
  Write-Host 'PASS: Docker Compose' -ForegroundColor Green
  & docker compose @dc ps -a
}
else { Write-Host 'No continuar: faltan archivos requeridos.' -ForegroundColor Yellow; exit 1 }
