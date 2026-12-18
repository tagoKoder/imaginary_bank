
#!/usr/bin/env bash
set -euo pipefail

BUCKET="${KYC_BUCKET:-imaginarybank-kyc-local}"

cat > /tmp/imaginarybank-kyc-cors.json <<'EOF'
{
  "CORSRules": [
    {
      "AllowedOrigins": [
        "http://localhost:4200",
        "http://127.0.0.1:4200"
      ],
      "AllowedMethods": [
        "GET",
        "PUT",
        "HEAD"
      ],
      "AllowedHeaders": ["*"],
      "ExposeHeaders": ["ETag"],
      "MaxAgeSeconds": 3600
    }
  ]
}
EOF

echo "Configuring S3 CORS for bucket: ${BUCKET}"

awslocal s3api head-bucket --bucket "$BUCKET"

awslocal s3api put-bucket-cors \
  --bucket "$BUCKET" \
  --cors-configuration file:///tmp/imaginarybank-kyc-cors.json

echo "KYC S3 CORS configured successfully"
