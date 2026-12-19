CREATE TABLE IF NOT EXISTS identity_registration_otp (
    registration_id UUID PRIMARY KEY,
    email VARCHAR(254) NOT NULL,
    capability_hash CHAR(64) NOT NULL,
    otp_hash CHAR(64),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    verified BOOLEAN NOT NULL DEFAULT FALSE,
    token_expires_at TIMESTAMPTZ NOT NULL,
    otp_expires_at TIMESTAMPTZ NOT NULL,
    last_sent_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_identity_registration_otp_expiry
  ON identity_registration_otp (token_expires_at);
