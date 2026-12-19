#requires -Version 5.1
[CmdletBinding()]
param([Parameter(Mandatory=$true)][string[]]$ComposeArgs,[switch]$VerifyOnly)
$ErrorActionPreference = 'Stop'
function Invoke-Aws([string[]]$Arguments) {
    $result = & docker compose @ComposeArgs exec -T localstack awslocal @Arguments --endpoint-url http://localhost:4566 --region us-east-1 --output json
    if ($LASTEXITCODE -ne 0) { throw "LocalStack command failed: $($Arguments[0]) $($Arguments[1])" }
    if ($result) { return ($result -join "`n" | ConvertFrom-Json) }
}
# Send JSON via a file instead of relying on Windows native CLI quote passing.
function Invoke-AwsJson([string[]]$Arguments, $InputObject) {
    $temp = [IO.Path]::GetTempFileName()
    $remote = "/tmp/imaginary-bank-" + [guid]::NewGuid().ToString('N') + ".json"
    try {
        [IO.File]::WriteAllText($temp, ($InputObject | ConvertTo-Json -Depth 40 -Compress), [Text.UTF8Encoding]::new($false))
        & docker compose @ComposeArgs cp $temp "localstack:$remote" | Out-Null
        if ($LASTEXITCODE -ne 0) { throw 'Could not copy JSON into LocalStack' }
        return Invoke-Aws ($Arguments + @('--cli-input-json',"file://$remote"))
    } finally {
        Remove-Item -LiteralPath $temp -ErrorAction SilentlyContinue
        & docker compose @ComposeArgs exec -T localstack rm -f $remote | Out-Null
    }
}
# The existing READY hook provisions queues and audit infrastructure. Never purge/recreate them.
$dlq = (Invoke-Aws @('sqs','get-queue-url','--queue-name','ledger-events-dlq')).QueueUrl
if (-not $dlq) { throw 'ledger-events-dlq missing; inspect the READY hook' }
$dlqArn = (Invoke-Aws @('sqs','get-queue-attributes','--queue-url',$dlq,'--attribute-names','QueueArn')).Attributes.QueueArn
if ($dlqArn -ne 'arn:aws:sqs:us-east-1:000000000000:ledger-events-dlq') { throw 'Unexpected local DLQ ARN' }
$queue = (Invoke-Aws @('sqs','get-queue-url','--queue-name','ledger-events')).QueueUrl
if (-not $queue) { throw 'ledger-events queue missing' }
$attributes = (Invoke-Aws @('sqs','get-queue-attributes','--queue-url',$queue,'--attribute-names','All')).Attributes
$arn = $attributes.QueueArn
if ($arn -ne 'arn:aws:sqs:us-east-1:000000000000:ledger-events') { throw 'Refusing non-local or unexpected queue ARN' }
if (-not $attributes.RedrivePolicy) {
    if ($VerifyOnly) { throw 'Missing redrive policy' }
    $redrive = @{deadLetterTargetArn=$dlqArn;maxReceiveCount='5'} | ConvertTo-Json -Compress
    $null = Invoke-AwsJson @('sqs','set-queue-attributes') @{QueueUrl=$queue;Attributes=@{RedrivePolicy=$redrive}}
} else {
    $redrive = $attributes.RedrivePolicy | ConvertFrom-Json
    if ($redrive.deadLetterTargetArn -ne $dlqArn -or [int]$redrive.maxReceiveCount -lt 1) { throw 'Unexpected redrive policy; inspect before changing' }
}
$bus = 'default' 
$name = 'imaginarybank-local-ledger-posted-to-account-v1'
$ruleArn = "arn:aws:events:us-east-1:000000000000:rule/$name"
$targetId = 'ledger-events'
$rules = (Invoke-Aws @('events','list-rules','--event-bus-name',$bus)).Rules
Write-Host 'Rules already present on default bus:'
$rules | Select-Object Name, State, EventPattern | Format-Table -AutoSize
$managed = @($rules | Where-Object Name -eq $name)
if ($VerifyOnly -and $managed.Count -ne 1) { throw 'Managed rule missing' }
if ($managed.Count -gt 0) {
    if ($managed.Count -ne 1 -or $managed[0].Arn -ne $ruleArn) { throw 'Unexpected managed rule ARN' }
    if ($VerifyOnly -and $managed[0].State -ne 'ENABLED') { throw 'Managed rule disabled' }
    $pattern = $managed[0].EventPattern | ConvertFrom-Json
    if (@($pattern.PSObject.Properties).Count -ne 2 -or @($pattern.source).Count -ne 1 -or $pattern.source[0] -ne 'ledger-payments' -or @($pattern.'detail-type').Count -ne 1 -or $pattern.'detail-type'[0] -ne 'ledger.posted') {
        throw 'Managed rule differs; inspect before replacing'
    }
    $targets = (Invoke-Aws @('events','list-targets-by-rule','--rule',$name,'--event-bus-name',$bus)).Targets
    foreach ($target in $targets) {
        if ($target.Id -ne $targetId -or $target.Arn -ne $arn -or $target.Input -or $target.InputPath -or $target.InputTransformer) { throw 'Unexpected managed target; refusing overwrite' }
    }
}
# Preserve existing policy statements. Never make the queue public.
$sid = 'ImaginaryBankLocalLedgerEventsRuleV1'
$statement = [ordered]@{
    Sid=$sid; Effect='Allow'; Principal=@{Service='events.amazonaws.com'}
    Action='sqs:SendMessage'; Resource=$arn
    Condition=@{ArnEquals=@{'aws:SourceArn'=$ruleArn}}
}
if ($attributes.Policy) { $policy = $attributes.Policy | ConvertFrom-Json }
else { $policy = [pscustomobject]@{Version='2012-10-17'; Statement=@()} }
$existing = @($policy.Statement | Where-Object { $_ -and $_.Sid -eq $sid })
if ($existing.Count -gt 0) {
    # Verify exact relevant restrictions rather than replacing an existing SID.
    $s = $existing[0]
    if ($existing.Count -ne 1 -or $s.Effect -ne 'Allow' -or $s.Action -ne 'sqs:SendMessage' -or $s.Resource -ne $arn -or $s.Principal.Service -ne 'events.amazonaws.com' -or $s.Condition.ArnEquals.'aws:SourceArn' -ne $ruleArn) { throw 'Managed policy SID differs; inspect first' }
} else {
    if ($VerifyOnly) { throw 'Managed queue policy statement missing' }
    $policy.Statement = @($policy.Statement | Where-Object { $_ }) + @($statement)
    $null = Invoke-AwsJson @('sqs','set-queue-attributes') @{QueueUrl=$queue;Attributes=@{Policy=($policy | ConvertTo-Json -Depth 40 -Compress)}}
}
if (-not $VerifyOnly) {
$patternJson = @{source=@('ledger-payments');'detail-type'=@('ledger.posted')} | ConvertTo-Json -Compress
$rule = Invoke-AwsJson @('events','put-rule') @{Name=$name;EventBusName=$bus;EventPattern=$patternJson;State='ENABLED';Description='Local Imaginary Bank ledger projection'}
if ($rule.RuleArn -ne $ruleArn) { throw 'Unexpected rule ARN' }
$result = Invoke-AwsJson @('events','put-targets') @{Rule=$name;EventBusName=$bus;Targets=@(@{Id=$targetId;Arn=$arn})}
if ($result.FailedEntryCount -ne 0) { throw 'EventBridge target configuration failed' }
}
$null = Invoke-Aws @('events','describe-rule','--name',$name,'--event-bus-name',$bus)
$targets = (Invoke-Aws @('events','list-targets-by-rule','--rule',$name,'--event-bus-name',$bus)).Targets
if (@($targets | Where-Object { $_.Id -eq $targetId -and $_.Arn -eq $arn }).Count -ne 1) { throw 'Target verification failed' }
Write-Host 'PASS: default / ledger-payments / ledger.posted -> ledger-events' -ForegroundColor Green
$attributes = (Invoke-Aws @('sqs','get-queue-attributes','--queue-url',$queue,'--attribute-names','All')).Attributes
$attributes | Select-Object ApproximateNumberOfMessages,ApproximateNumberOfMessagesNotVisible,RedrivePolicy | Format-List
if (-not $attributes.RedrivePolicy) { throw 'Redrive policy verification failed' }
$checked = $attributes.Policy | ConvertFrom-Json
if (@($checked.Statement | Where-Object { $_.Sid -eq $sid -and $_.Principal.Service -eq 'events.amazonaws.com' -and $_.Condition.ArnEquals.'aws:SourceArn' -eq $ruleArn -and $_.Resource -eq $arn -and $_.Action -eq 'sqs:SendMessage' -and $_.Effect -eq 'Allow' }).Count -ne 1) { throw 'Queue policy verification failed' }
Write-Host 'Existing rules and messages were not deleted. Overlapping routes can deliver duplicate events; Account deduplicates them.'
