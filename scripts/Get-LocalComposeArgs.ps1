#requires -Version 5.1
# Returns absolute -f paths so scripts work from any current directory.
param([switch]$InfrastructureOnly,[switch]$S3Alias)
$root = Split-Path -Parent $PSScriptRoot
$files = @('docker-compose.yml','compose.security-local.yaml')
if (-not $InfrastructureOnly) {
    $files += 'compose.apps-local.yaml'
    if ($S3Alias) { $files += 'compose.s3-local.yaml' }
}
foreach ($file in $files) {
    $path = Join-Path $root $file
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { throw "Missing Compose file: $file" }
    '-f'
    $path
}
