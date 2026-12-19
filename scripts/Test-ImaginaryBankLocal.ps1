#requires -Version 5.1
# Non-destructive infrastructure smoke tests; not full banking E2E.
param([switch]$S3Alias,[switch]$ExpectedPayments,[switch]$SkipPolicyAndOidc)
$ErrorActionPreference = 'Stop'
$dc = @(& "$PSScriptRoot/Get-LocalComposeArgs.ps1" -S3Alias:$S3Alias)
& docker compose @dc ps -a
if ($LASTEXITCODE -ne 0) { throw 'Compose ps failed' }
foreach ($svc in @('postgres','redis','localstack','mailpit','keycloak-db','keycloak','cedar-pdp','identity','account','ledger','bff')) {
    $id = @(& docker compose @dc ps -q $svc)
    if ($LASTEXITCODE -ne 0 -or $id.Count -ne 1) { throw "Missing running service: $svc" }
    $state = & docker inspect --format '{{.State.Status}}' $id[0]
    if ($LASTEXITCODE -ne 0 -or $state -ne 'running') { throw "Service not running: $svc" }
}
$migration = @(& docker compose @dc ps -a -q ledger-migrate)
if ($LASTEXITCODE -ne 0 -or $migration.Count -ne 1) { throw 'Migration container missing' }
$status = & docker inspect --format '{{.State.Status}}:{{.State.ExitCode}}' $migration[0]
if ($LASTEXITCODE -ne 0 -or $status -ne 'exited:0') { throw 'Flyway did not complete successfully' }
foreach ($svc in @('identity','account')) {
    $port = if ($svc -eq 'identity') {9091} else {9092}
    & docker compose @dc exec -T $svc /usr/local/bin/grpc_health_probe "-addr=127.0.0.1:$port"
    if ($LASTEXITCODE -ne 0) { throw "gRPC health failed: $svc" }
}
# Ledger/BFF image tools are unknown; bounded TCP checks on published loopback ports.
foreach ($port in @(19093,8080)) {
    $success = $false
    $until = (Get-Date).AddSeconds(45)
    do {
        $client = New-Object System.Net.Sockets.TcpClient
        try {
            $task = $client.ConnectAsync('127.0.0.1',$port)
            $success = $task.Wait(1000) -and $client.Connected
        } catch {} finally { $client.Dispose() }
        if (-not $success) { Start-Sleep -Seconds 1 }
    } while (-not $success -and (Get-Date) -lt $until)
    if (-not $success) { throw "TCP not reachable: $port" }
    Write-Host "PASS TCP: $port (not application-level health)" -ForegroundColor Green
}
$expected = if ($ExpectedPayments) {'true'} else {'false'}
foreach ($svc in @('account','ledger')) {
    $id = & docker compose @dc ps -q $svc
    $flag = @(& docker inspect --format '{{range .Config.Env}}{{println .}}{{end}}' $id | Where-Object { $_ -match '^PAYMENT_EXECUTION_ENABLED=' })
    if ($LASTEXITCODE -ne 0 -or $flag.Count -ne 1 -or $flag[0] -ne "PAYMENT_EXECUTION_ENABLED=$expected") { throw "Unexpected payment flag: $svc; run test with correct -ExpectedPayments" }
}
& "$PSScriptRoot/Test-LocalStackResources.ps1" -ComposeArgs $dc
if (-not $SkipPolicyAndOidc) {
    & "$PSScriptRoot/Test-KeycloakClients.ps1"
    & "$PSScriptRoot/Test-CedarPolicies.ps1"
}
Write-Host 'PASS infrastructure checks. Manual registration, TOTP, bonus, payment and balance tests remain required.' -ForegroundColor Green
