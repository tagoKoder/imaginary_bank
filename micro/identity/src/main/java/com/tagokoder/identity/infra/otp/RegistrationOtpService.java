package com.tagokoder.identity.infra.otp;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Independent registration capability + email OTP. Never treats registration_id as proof of possession. */
@Service
public final class RegistrationOtpService {
    private static final Duration CAPABILITY_TTL = Duration.ofMinutes(45);
    private static final Duration OTP_TTL = Duration.ofMinutes(10);
    private static final Duration RESEND_COOLDOWN = Duration.ofSeconds(60);
    private static final int MAX_ATTEMPTS = 5;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final RegistrationOtpSender sender;
    private final byte[] key;
    private final SecureRandom rng = new SecureRandom();
    private static final Logger log =
        LoggerFactory.getLogger(RegistrationOtpService.class);

    public RegistrationOtpService(
            JdbcTemplate jdbc,
            TransactionTemplate transaction,
            RegistrationOtpSender sender,
            @Value("${registration.otp.hmac-key-b64:}") String keyBase64) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.sender = sender;
        try {
            key = Base64.getDecoder().decode(keyBase64);
        } catch (RuntimeException e) {
            throw new IllegalStateException("REGISTRATION_OTP_HMAC_KEY_B64 is invalid", e);
        }
        if (key.length < 32) {
            throw new IllegalStateException("REGISTRATION_OTP_HMAC_KEY_B64 must decode to >=32 bytes");
        }
    }

    /** Called once after StartRegistration has durably persisted the intent. Return secret only to BFF. */

    public String issue(UUID registrationId, String email) {

        if (registrationId == null
                || email == null
                || email.isBlank()) {
            throw new IllegalArgumentException(
                    "Registration and email required");
        }

        String normalizedEmail =
                email.trim().toLowerCase(java.util.Locale.ROOT);

        if (normalizedEmail.length() > 254
                || !normalizedEmail.contains("@")) {
            throw new IllegalArgumentException(
                    "Valid email required");
        }

        log.info(
                "registration.otp.issue.begin registration_id={}",
                registrationId
        );

        byte[] capability = new byte[32];
        rng.nextBytes(capability);

        String token = Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(capability);

        String otp = String.format(
                java.util.Locale.ROOT,
                "%06d",
                rng.nextInt(1_000_000)
        );

        Instant now = Instant.now();

        String capHash =
                mac("cap:" + registrationId + ":" + token);

        String otpHash =
                mac("otp:" + registrationId + ":" + otp);

        log.info(
                "registration.otp.db.insert.begin registration_id={}",
                registrationId
        );

        transaction.executeWithoutResult(status ->
                jdbc.update("""
                        INSERT INTO identity_registration_otp
                        (registration_id, email, capability_hash,
                        otp_hash, attempts, verified,
                        token_expires_at, otp_expires_at, last_sent_at)
                        VALUES (?, ?, ?, ?, 0, false, ?, ?, ?)
                        """,
                        registrationId,
                        normalizedEmail,
                        capHash,
                        otpHash,
                        java.sql.Timestamp.from(
                                now.plus(CAPABILITY_TTL)),
                        java.sql.Timestamp.from(
                                now.plus(OTP_TTL)),
                        java.sql.Timestamp.from(now))
        );

        log.info(
                "registration.otp.db.insert.success registration_id={}",
                registrationId
        );

        log.info(
                "registration.otp.delivery.begin registration_id={}",
                registrationId
        );

        sender.sendCode(normalizedEmail, otp);

        log.info(
                "registration.otp.delivery.accepted registration_id={}",
                registrationId
        );

        return token;
    }


    public void resend(UUID registrationId, String capability) {
        String otp = String.format(java.util.Locale.ROOT, "%06d", rng.nextInt(1_000_000));
        Instant now = Instant.now();
        String email = transaction.execute(s -> {
            Row row = locked(registrationId);
            validateCapability(registrationId, capability, row, now);
            if (row.verified) throw new IllegalStateException("Already verified");
            if (row.lastSentAt.plus(RESEND_COOLDOWN).isAfter(now)) {
                throw new IllegalStateException("Retry later");
            }
            jdbc.update("""
                UPDATE identity_registration_otp
                SET otp_hash = ?, attempts = 0, otp_expires_at = ?, last_sent_at = ?
                WHERE registration_id = ?
                """, mac("otp:" + registrationId + ":" + otp),
                java.sql.Timestamp.from(now.plus(OTP_TTL)), java.sql.Timestamp.from(now), registrationId);
            return row.email;
        });
        sender.sendCode(email, otp);
    }

    public boolean verify(UUID registrationId, String capability, String code) {
        if (code == null || !code.matches("[0-9]{6}")) return false;
        return Boolean.TRUE.equals(transaction.execute(s -> {
            Instant now = Instant.now();
            Row row = locked(registrationId);
            validateCapability(registrationId, capability, row, now);
            if (row.verified) return true;
            if (row.attempts >= MAX_ATTEMPTS || !now.isBefore(row.otpExpiresAt)) return false;
            jdbc.update("UPDATE identity_registration_otp SET attempts = attempts + 1 WHERE registration_id = ?", registrationId);
            if (!constantEquals(row.otpHash, mac("otp:" + registrationId + ":" + code))) return false;
            jdbc.update("UPDATE identity_registration_otp SET verified = true, otp_hash = NULL WHERE registration_id = ?", registrationId);
            return true;
        }));
    }

    /** Must be called before KYC confirmation and before activation, with the secret from the BFF. */
    public void requireVerified(UUID registrationId, String capability) {
        Row row = jdbc.query("""
            SELECT email, capability_hash, otp_hash, attempts, verified,
                   token_expires_at, otp_expires_at, last_sent_at
            FROM identity_registration_otp WHERE registration_id = ?
            """, (rs, n) -> row(rs), registrationId).stream().findFirst()
                .orElseThrow(() -> new SecurityException("Invalid registration credential"));
        validateCapability(registrationId, capability, row, Instant.now());
        if (!row.verified) throw new SecurityException("Email verification required");
    }

    private Row locked(UUID id) {
        if (id == null) throw new SecurityException("Invalid registration credential");
        return jdbc.query("""
            SELECT email, capability_hash, otp_hash, attempts, verified,
                   token_expires_at, otp_expires_at, last_sent_at
            FROM identity_registration_otp WHERE registration_id = ? FOR UPDATE
            """, (rs, n) -> row(rs), id).stream().findFirst()
                .orElseThrow(() -> new SecurityException("Invalid registration credential"));
    }

    private static Row row(ResultSet rs) throws SQLException {
        return new Row(rs.getString("email"), rs.getString("capability_hash"),
                rs.getString("otp_hash"), rs.getInt("attempts"), rs.getBoolean("verified"),
                rs.getTimestamp("token_expires_at").toInstant(),
                rs.getTimestamp("otp_expires_at").toInstant(),
                rs.getTimestamp("last_sent_at").toInstant());
    }

    private void validateCapability(UUID id, String token, Row row, Instant now) {
        if (id == null || token == null || token.isBlank() || token.length() > 256 ||
                !now.isBefore(row.tokenExpiresAt) ||
                !constantEquals(row.capabilityHash, mac("cap:" + id + ":" + token))) {
            throw new SecurityException("Invalid or expired registration credential");
        }
    }

    private String mac(String text) {
        try {
            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(hmac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC unavailable", e);
        }
    }

    private static boolean constantEquals(String a, String b) {
        return a != null && b != null && MessageDigest.isEqual(
                a.getBytes(StandardCharsets.US_ASCII), b.getBytes(StandardCharsets.US_ASCII));
    }

    private record Row(String email, String capabilityHash, String otpHash, int attempts,
                       boolean verified, Instant tokenExpiresAt, Instant otpExpiresAt, Instant lastSentAt) {}
}
