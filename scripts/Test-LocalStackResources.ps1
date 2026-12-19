#requires -Version 5.1
# Read-only smoke checks. Never consumes real messages or publishes a ledger event.
param([Parameter(Mandatory=$true)][string[]]$ComposeArgs)
$ErrorActionPreference = 'Stop'
function Check-Aws([string[]]$Arguments) {
    & docker compose @ComposeArgs exec -T localstack awslocal @Arguments --endpoint-url http://localhost:4566 --region us-east-1 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "LocalStack check failed: $($Arguments -join ' ')" }
    Write-Host "PASS LocalStack: $($Arguments -join ' ')" -ForegroundColor Green
}
Check-Aws @('s3api','head-bucket','--bucket','imaginarybank-kyc-local')
Check-Aws @('events','describe-event-bus','--name','imaginarybank-audit')
Check-Aws @('sns','get-topic-attributes','--topic-arn','arn:aws:sns:us-east-1:000000000000:imaginarybank-notifications')
foreach ($queue in @('imaginarybank-audit-queue','imaginarybank-audit-dlq','ledger-events','ledger-events-dlq')) {
    Check-Aws @('sqs','get-queue-url','--queue-name',$queue)
}
& "$PSScriptRoot/Configure-LocalLedgerEvents.ps1" -ComposeArgs $ComposeArgs -VerifyOnly
