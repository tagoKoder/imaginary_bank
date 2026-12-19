#requires -Version 5.1
# Tests the actual local PDP, covering 14 actions plus negative cases.
# Uses curl config over STDIN so the shared key is not exposed in Docker arguments.
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$envPath = Join-Path $root 'infra/authz/local-pdp/.env'
$line = Get-Content -LiteralPath $envPath | Where-Object { $_ -match '^PDP_SHARED_KEY=' } | Select-Object -First 1
if (-not $line) { throw 'PDP shared key missing' }
$key = $line.Substring('PDP_SHARED_KEY='.Length).Trim().Trim('"').Trim("'")
if ($key.Length -lt 32 -or $key -match '[\r\n]') { throw 'Invalid PDP key' }
$network = @(& docker inspect bank-cedar-pdp --format '{{range $n, $v := .NetworkSettings.Networks}}{{println $n}}{{end}}' | Where-Object { $_.Trim() })
if ($LASTEXITCODE -ne 0 -or $network.Count -ne 1) { throw 'Cannot identify unique PDP network' }
$schema = Get-Content -LiteralPath (Join-Path $root 'infra/authz/cedar/policies/schema.json') -Raw | ConvertFrom-Json
$fixturePath = Join-Path $root `
    'infra/authz/fixtures/local-policy-cases.json'

$cases = Get-Content -LiteralPath $fixturePath -Raw |
    ConvertFrom-Json

if (-not $cases -or $cases.Count -eq 0) {
    throw 'No policy fixtures found'
}

Write-Host "Loaded $($cases.Count) Cedar policy cases"
foreach ($name in @('bank.cedar','schema.json')) {
    $local = (Get-FileHash (Join-Path $root "infra/authz/cedar/policies/$name") -Algorithm SHA256).Hash.ToLowerInvariant()
    $remote = & docker exec bank-cedar-pdp sha256sum "/policies/$name"
    if ($LASTEXITCODE -ne 0 -or (($remote -split '\s+')[0]).ToLowerInvariant() -ne $local) { throw "PDP mounted file differs: $name" }
}
function Escape-Curl([string]$s) { return $s.Replace('\','\\').Replace('"','\"') }
foreach ($case in $cases) {

    if ($case.id -isnot [string] -or -not $case.request) {
        throw 'Invalid policy fixture structure'
    }

    Write-Host "RUN $($case.id)" -ForegroundColor Cyan

    $action = $case.id.Split('/')[0]
    if (-not $schema.ImaginaryBank.actions.PSObject.Properties[$action]) { throw "Fixture action absent from schema: $action" }
    $json = $case.request | ConvertTo-Json -Depth 30 -Compress
    $config = @(
        'url = "http://cedar-pdp:8088/authorize"'
        'request = "POST"'
        ('header = "x-pdp-key: ' + (Escape-Curl $key) + '"')
        'header = "Content-Type: application/json"'
        ('data-binary = "' + (Escape-Curl $json) + '"')
        'write-out = "\nHTTP_STATUS:%{http_code}"'
        'silent'
        'show-error'
        'max-time = 8'
    ) -join "`n"
    $raw = $config | & docker run --rm -i --network ($network[0].Trim()) curlimages/curl:8.11.1 --config -
    if ($LASTEXITCODE -ne 0) { throw "PDP transport failure: $($case.id)" }
    $response = $raw -join "`n"
    if ($response -notmatch '(?s)^(.*?)\s*HTTP_STATUS:(\d{3})\s*$') {
        throw "Invalid PDP response format: $($case.id)"
    }

    $responseBody = $Matches[1].Trim()
    $httpStatus = [int]$Matches[2]

    if ($httpStatus -ne 200) {
        throw "PDP HTTP $httpStatus - case=$($case.id)"
    }
    $decision = ($responseBody | ConvertFrom-Json).decision

    if ($decision -notin @('ALLOW', 'DENY')) {
        throw "Invalid PDP decision: $($case.id)"
    }
    if ($decision -ne $case.expected) { throw "FAIL $($case.id) expected=$($case.expected) got=$decision" }
    Write-Host "PASS $($case.id): $decision" -ForegroundColor Green
}
Write-Host "PASS $($cases.Count) policy cases. Not end-to-end gRPC or banking tests." -ForegroundColor Green
