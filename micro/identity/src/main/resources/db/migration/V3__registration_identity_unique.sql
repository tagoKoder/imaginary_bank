
-- Una identidad no puede reclamar múltiples
-- expedientes de onboarding.

CREATE UNIQUE INDEX IF NOT EXISTS
    uq_registration_intents_identity_id
ON registration_intents (identity_id)
WHERE identity_id IS NOT NULL;

-- Permitir solamente identidades previamente creadas.

ALTER TABLE registration_intents
    ADD CONSTRAINT fk_registration_identity
    FOREIGN KEY (identity_id)
    REFERENCES identities(id);
