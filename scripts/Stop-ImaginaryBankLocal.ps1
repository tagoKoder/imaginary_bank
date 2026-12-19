#requires -Version 5.1
# Stop only, never remove containers, networks or volumes.
param([switch]$S3Alias)
$ErrorActionPreference = 'Stop'
$dc = @(& "$PSScriptRoot/Get-LocalComposeArgs.ps1" -S3Alias:$S3Alias)
& docker compose @dc stop
if ($LASTEXITCODE -ne 0) { throw 'Compose stop failed' }
