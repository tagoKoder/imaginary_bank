package com.tagokoder.identity.application.service;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.tagokoder.identity.application.IdentitySecurityProperties;
import com.tagokoder.identity.application.IdentitySessionProperties;
import com.tagokoder.identity.domain.model.Identity;
import com.tagokoder.identity.domain.model.Session;
import com.tagokoder.identity.domain.port.in.CreateSessionUseCase;
import com.tagokoder.identity.domain.port.in.GetSessionInfoUseCase;
import com.tagokoder.identity.domain.port.in.LogoutSessionUseCase;
import com.tagokoder.identity.domain.port.in.RefreshSessionUseCase;
import com.tagokoder.identity.domain.port.out.IdentityLinkRepositoryPort;
import com.tagokoder.identity.domain.port.out.IdentityRepositoryPort;
import com.tagokoder.identity.domain.port.out.OidcIdpClientPort;
import com.tagokoder.identity.domain.port.out.SessionRepositoryPort;
import com.tagokoder.identity.infra.security.TokenCrypto;
import com.tagokoder.identity.infra.security.TokenHasher;

@Service
public class SessionService implements CreateSessionUseCase, RefreshSessionUseCase, LogoutSessionUseCase, GetSessionInfoUseCase {

    private final SessionRepositoryPort sessions;
    private final OidcIdpClientPort idp;
    private final IdentitySessionProperties sessionProps;
    private final TokenHasher hasher;
    private final TokenCrypto crypto;
    private final IdentityRepositoryPort identities;
    private final IdentityLinkRepositoryPort identityLinks;
    private final TokenCrypto refreshCrypto;
    private final TokenCrypto accessCrypto;

    public SessionService(SessionRepositoryPort sessions,
                          OidcIdpClientPort idp,
                          IdentitySessionProperties sessionProps,
                          IdentitySecurityProperties secProps,
                          IdentityRepositoryPort identities,
                          IdentityLinkRepositoryPort identityLinks) {
        this.sessions = sessions;
        this.idp = idp;
        this.sessionProps = sessionProps;
        this.hasher = new TokenHasher(secProps.getRefreshTokenPepper());
        this.crypto = new TokenCrypto(secProps.getRefreshTokenEncKeyB64());
        this.identities = identities;
        this.identityLinks = identityLinks;
        this.refreshCrypto = new TokenCrypto(secProps.getRefreshTokenEncKeyB64());
        this.accessCrypto  = new TokenCrypto(secProps.getAccessTokenEncKeyB64());
    }

    @Override
    public SessionInfo get(UUID sessionId, String ip, String userAgent) {
        var s = sessions.findById(sessionId).orElseThrow(() -> new IllegalStateException("Session not found"));

        var now = Instant.now();
        if (s.getRevokedAt() != null) throw new IllegalStateException("Session revoked");
        if (s.getExpiresAt() != null && s.getExpiresAt().isBefore(now)) throw new IllegalStateException("Session expired");
        if (s.getAbsoluteExpiresAt() != null && s.getAbsoluteExpiresAt().isBefore(now))
            throw new IllegalStateException("Session absolute expiry reached");

        var identity = identities.findById(s.getIdentityId()).orElseThrow(() -> new IllegalStateException("Identity not found"));
        long expiresIn = Duration.between(now, s.getExpiresAt()).getSeconds();
        if (expiresIn < 0) expiresIn = 0;
        String customerId = identityLinks.findCustomerIdByIdentityId(identity.getId()).orElse("");

        String at = "";
        long atExpIn = 0;

        if (s.getAccessTokenEnc() != null && s.getAccessTokenExpiresAt() != null) {
        long sec = Duration.between(now, s.getAccessTokenExpiresAt()).getSeconds();
        if (sec > 0) {
            at = accessCrypto.decrypt(s.getAccessTokenEnc());
            atExpIn = sec;
        }
        }

        return new SessionInfo(
                identity.getId(),
                identity.getSubjectIdOidc(),
                identity.getProvider(),
                identity.getUserStatus().name(),
                expiresIn,
                customerId,
                at,
                atExpIn
        );
    }

    @Override
    @Transactional
    public CreatedSession createSession(Identity identity,
                                        String refreshToken,
                                        String accessToken,
                                        long accessTokenExpiresIn,
                                        String ip,
                                        String ua) {
        UUID sid = UUID.randomUUID();
        Instant now = Instant.now();

        Session s = new Session();
        s.setSessionId(sid);
        s.setIdentityId(identity.getId());
        s.setCreatedAt(now);
        s.setExpiresAt(now.plusSeconds(sessionProps.getTtlSeconds()));
        s.setAbsoluteExpiresAt(now.plusSeconds(sessionProps.getAbsoluteTtlSeconds()));
        s.setRevokedAt(null);
        s.setRotatedToSessionId(null);
        s.setIp(ip);
        s.setUa(ua);

        s.setRefreshTokenHash(hasher.hmacSha256(refreshToken));
        s.setRefreshTokenEnc(refreshCrypto.encrypt(refreshToken));
        s.setAccessTokenEnc(accessCrypto.encrypt(accessToken));
        s.setAccessTokenExpiresAt(now.plusSeconds(accessTokenExpiresIn));

        sessions.save(s);

        return new CreatedSession(sid, sessionProps.getTtlSeconds());
    }

    @Override
    @Transactional
    public RefreshedSession refresh(UUID sessionId, String ip, String ua) {
        Session cur = sessions.findByIdForUpdate(sessionId)
                .orElseThrow(() -> new IllegalStateException("Session not found"));

        Instant now = Instant.now();
        if (cur.getRevokedAt() != null) throw new IllegalStateException("Session revoked");
        if (cur.getExpiresAt() == null || !now.isBefore(cur.getExpiresAt())) throw new IllegalStateException("Session expired");
        if (cur.getAbsoluteExpiresAt() == null || !now.isBefore(cur.getAbsoluteExpiresAt()))
            throw new IllegalStateException("Session absolute expiry reached");

        String refreshToken = crypto.decrypt(cur.getRefreshTokenEnc());

        // Refresh en OP
        var token = idp.refreshTokens(refreshToken);

        // Rotación de refresh token
        String newRefresh = (token.refreshToken != null && !token.refreshToken.isBlank())
                ? token.refreshToken
                : refreshToken;

        UUID newSid = UUID.randomUUID();

        Session next = new Session();
        next.setSessionId(newSid);
        next.setIdentityId(cur.getIdentityId());
        next.setCreatedAt(now);
        Instant nextExpiry = now.plusSeconds(sessionProps.getTtlSeconds());
        if (nextExpiry.isAfter(cur.getAbsoluteExpiresAt())) nextExpiry = cur.getAbsoluteExpiresAt();
        next.setExpiresAt(nextExpiry);
        next.setAbsoluteExpiresAt(cur.getAbsoluteExpiresAt());
        next.setIp(ip);
        next.setUa(ua);
        next.setRevokedAt(null);
        next.setRotatedToSessionId(null);
        next.setRefreshTokenHash(hasher.hmacSha256(newRefresh));
        next.setRefreshTokenEnc(crypto.encrypt(newRefresh));
        next.setAccessTokenEnc(accessCrypto.encrypt(token.accessToken));
        next.setAccessTokenExpiresAt(now.plusSeconds(token.expiresIn));

        // 1) INSERT primero (para satisfacer la FK)
        sessions.save(next);

        // 2) UPDATE después (ya existe newSid)
        cur.setRevokedAt(now);
        cur.setRotatedToSessionId(newSid);
        sessions.save(cur);

        return new RefreshedSession(newSid, Duration.between(now, nextExpiry).getSeconds(), token.accessToken, token.expiresIn);
    }

    @Override
    @Transactional
    public void logout(UUID sessionId) {
        Session cur = sessions.findByIdForUpdate(sessionId)
                .orElseThrow(() -> new IllegalStateException("Session not found"));

        Instant now = Instant.now();
        if (cur.getRevokedAt() != null) return;

        String refreshToken = crypto.decrypt(cur.getRefreshTokenEnc());
        idp.revokeRefreshToken(refreshToken);

        cur.setRevokedAt(now);
        sessions.save(cur);
    }
}
