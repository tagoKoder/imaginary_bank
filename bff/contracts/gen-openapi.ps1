
$ErrorActionPreference = "Stop"

# Raíz del repositorio BFF
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path

# Especificación OpenAPI instalada mediante npm
$spec = "node_modules/@tagokoder/bff-openapi/openapi/bff.openapi.yaml"

# Destino del código Go generado
$outDir = Join-Path $repoRoot "internal/api/rest/gen/openapi"

if (-not (Test-Path (Join-Path $repoRoot $spec))) {
    throw "No se encontro el contrato OpenAPI. Ejecuta npm ci."
}

New-Item -ItemType Directory -Force -Path $outDir | Out-Null

Write-Host "Generando contrato REST de BFF..." -ForegroundColor Cyan
Write-Host "Version: github.com/deepmap/oapi-codegen v1.16.3"

# Ejecutar Go directamente, sin sh -c y sin CRLF.
docker run --rm `
    --mount "type=bind,source=$repoRoot,target=/workspace" `
    --mount "type=volume,source=imaginarybank-oapi-go-cache,target=/go/pkg/mod" `
    --workdir /workspace `
    --entrypoint go `
    golang:1.23-bookworm `
    run github.com/deepmap/oapi-codegen/cmd/oapi-codegen@v1.16.3 `
    -generate "types,chi-server,strict-server,spec" `
    -o "internal/api/rest/gen/openapi/openapi.gen.go" `
    -package openapi `
    $spec

if ($LASTEXITCODE -ne 0) {
    throw "Error generando OpenAPI. Docker devolvio codigo $LASTEXITCODE"
}

Write-Host "Contrato OpenAPI generado correctamente." -ForegroundColor Green
