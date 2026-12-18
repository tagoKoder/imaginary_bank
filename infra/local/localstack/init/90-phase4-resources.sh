#!/usr/bin/env bash
# Imaginary Bank / phase 4. Run in the LocalStack container (READY hook or manually).
set -euo pipefail
export AWS_DEFAULT_REGION="${AWS_DEFAULT_REGION:-us-east-1}"
export AWS_ACCESS_KEY_ID="${AWS_ACCESS_KEY_ID:-test}"
export AWS_SECRET_ACCESS_KEY="${AWS_SECRET_ACCESS_KEY:-test}"
export AWS_PAGER=""

BUS="${EVENTBUS_NAME:-imaginarybank-audit}"
AUDIT_Q="${AUDIT_QUEUE_NAME:-imaginarybank-audit-queue}"
AUDIT_DLQ="${AUDIT_DLQ_NAME:-imaginarybank-audit-dlq}"
LEDGER_Q="${LEDGER_EVENTS_QUEUE_NAME:-ledger-events}"
LEDGER_DLQ="${LEDGER_EVENTS_DLQ_NAME:-ledger-events-dlq}"
TOPIC="${NOTIFICATIONS_TOPIC:-imaginarybank-notifications}"
BUCKET="${KYC_BUCKET:-imaginarybank-kyc-local}"
ACCOUNT="000000000000"

say() { printf '[phase4] %s\n' "$*"; }
queue_url() { awslocal sqs get-queue-url --queue-name "$1" --query QueueUrl --output text; }
ensure_queue() {
  local name="$1"
  if ! awslocal sqs get-queue-url --queue-name "$name" >/dev/null 2>&1; then
    awslocal sqs create-queue --queue-name "$name" >/dev/null
    say "queue created: $name"
  else
    say "queue exists: $name"
  fi
}
queue_arn() { awslocal sqs get-queue-attributes --queue-url "$(queue_url "$1")" --attribute-names QueueArn --query 'Attributes.QueueArn' --output text; }
set_redrive() {
  local q="$1" dlq="$2" attrs
  attrs="$(python3 - "$(queue_arn "$dlq")" <<'PY'
import json,sys
print(json.dumps({'RedrivePolicy':json.dumps({'deadLetterTargetArn':sys.argv[1],'maxReceiveCount':5})}))
PY
)"
  awslocal sqs set-queue-attributes --queue-url "$(queue_url "$q")" --attributes "$attrs" >/dev/null
}
set_eventbridge_queue_policy() {
  local queue="$1" rule="$2" qarn attrs
  qarn="$(queue_arn "$queue")"
  attrs="$(python3 - "$qarn" "$BUS" "$rule" "$AWS_DEFAULT_REGION" "$ACCOUNT" <<'PY'
import json,sys
qarn,bus,rule,region,acct=sys.argv[1:]
source=f'arn:aws:events:{region}:{acct}:rule/{bus}/{rule}'
policy={'Version':'2012-10-17','Statement':[{'Sid':'AllowEventBridgePhase4','Effect':'Allow','Principal':{'Service':'events.amazonaws.com'},'Action':'sqs:SendMessage','Resource':qarn,'Condition':{'ArnEquals':{'aws:SourceArn':source}}}]}
print(json.dumps({'Policy':json.dumps(policy)}))
PY
)"
  # Dedicated phase-4 queues are owned by this bootstrap. Preserve the redrive attribute.
  awslocal sqs set-queue-attributes --queue-url "$(queue_url "$queue")" --attributes "$attrs" >/dev/null
}

say 'bootstrap starting (idempotent)'
if ! awslocal s3api head-bucket --bucket "$BUCKET" >/dev/null 2>&1; then
  awslocal s3api create-bucket --bucket "$BUCKET" --region "$AWS_DEFAULT_REGION" >/dev/null
  say "bucket created: $BUCKET"
else
  say "bucket exists: $BUCKET"
fi
awslocal s3api put-public-access-block --bucket "$BUCKET" --public-access-block-configuration 'BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true' >/dev/null
awslocal s3api put-bucket-cors --bucket "$BUCKET" --cors-configuration '{"CORSRules":[{"AllowedOrigins":["http://localhost:4200","http://127.0.0.1:4200","http://localhost:8080"],"AllowedMethods":["GET","PUT","HEAD"],"AllowedHeaders":["content-type","x-amz-*","x-amz-security-token"],"ExposeHeaders":["ETag"],"MaxAgeSeconds":300}]}' >/dev/null

for q in "$AUDIT_DLQ" "$AUDIT_Q" "$LEDGER_DLQ" "$LEDGER_Q"; do ensure_queue "$q"; done
set_redrive "$AUDIT_Q" "$AUDIT_DLQ"
set_redrive "$LEDGER_Q" "$LEDGER_DLQ"

if ! awslocal events describe-event-bus --name "$BUS" >/dev/null 2>&1; then
  awslocal events create-event-bus --name "$BUS" >/dev/null
  say "bus created: $BUS"
else
  say "bus exists: $BUS"
fi

AUDIT_RULE="imaginarybank-route-audit"
LEDGER_RULE="imaginarybank-route-ledger-events"
awslocal events put-rule --name "$AUDIT_RULE" --event-bus-name "$BUS" --state ENABLED --event-pattern '{"detail-type":["AuditEvent"]}' >/dev/null
awslocal events put-rule --name "$LEDGER_RULE" --event-bus-name "$BUS" --state ENABLED --event-pattern '{"source":["ledger-payments"],"detail-type":["ledger.posted","payment.posted"]}' >/dev/null
set_eventbridge_queue_policy "$AUDIT_Q" "$AUDIT_RULE"
set_eventbridge_queue_policy "$LEDGER_Q" "$LEDGER_RULE"
awslocal events put-targets --event-bus-name "$BUS" --rule "$AUDIT_RULE" --targets "Id=audit-sqs,Arn=$(queue_arn "$AUDIT_Q")" >/dev/null
awslocal events put-targets --event-bus-name "$BUS" --rule "$LEDGER_RULE" --targets "Id=ledger-sqs,Arn=$(queue_arn "$LEDGER_Q")" >/dev/null

if ! awslocal sns list-topics --query 'Topics[].TopicArn' --output text | grep -Fq ":${TOPIC}"; then
  awslocal sns create-topic --name "$TOPIC" >/dev/null
  say "topic created: $TOPIC"
else
  say "topic exists: $TOPIC"
fi
say "ready: bus=$BUS; queues=$AUDIT_Q,$LEDGER_Q; bucket=$BUCKET; topic=$TOPIC"
