package com.tagokoder.account.infra.security.oauth;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public final class ServiceTokenProvider {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();
    private final ObjectMapper mapper = new ObjectMapper();

    private final URI tokenUri;
    private final String clientId;
    private final String clientSecret;
    private final String scope;

    private String cachedToken;
    private Instant refreshAt = Instant.EPOCH;

    public ServiceTokenProvider(
            @Value("${app.security.service-token.url:}") String tokenUrl,
            @Value("${app.security.service-token.client-id:}") String clientId,
            @Value("${app.security.service-token.client-secret:}") String clientSecret,
            @Value("${app.security.service-token.scope:}") String scope) {

        this.tokenUri = URI.create(require(tokenUrl, "app.security.service-token.url"));
        if (!"https".equalsIgnoreCase(tokenUri.getScheme())
                && !"http".equalsIgnoreCase(tokenUri.getScheme())) {
            throw new IllegalStateException("Unsupported service OAuth token URL scheme");
        }

        this.clientId = require(clientId, "app.security.service-token.client-id");
        this.clientSecret = require(clientSecret, "app.security.service-token.client-secret");
        this.scope = scope == null ? "" : scope.trim();
    }

    public synchronized String getAccessToken() {
        if (cachedToken != null && Instant.now().isBefore(refreshAt)) {
            return cachedToken;
        }

        String basic = Base64.getEncoder().encodeToString(
                (clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));

        String body = "grant_type=client_credentials";
        if (!scope.isBlank()) {
            body += "&scope=" + URLEncoder.encode(scope, StandardCharsets.UTF_8);
        }

        try {
            HttpRequest request = HttpRequest.newBuilder(tokenUri)
                    .timeout(REQUEST_TIMEOUT)
                    .header("Authorization", "Basic " + basic)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException(
                        "Service OAuth token endpoint returned HTTP " + response.statusCode());
            }

            JsonNode json = mapper.readTree(response.body());
            String token = json.path("access_token").asText("");
            long expiresIn = json.path("expires_in").asLong(0);
            String tokenType = json.path("token_type").asText("");

            if (token.isBlank() || expiresIn <= 0 || !"Bearer".equalsIgnoreCase(tokenType)) {
                throw new IllegalStateException("Service OAuth token response is incomplete");
            }

            long safetySeconds = Math.min(30L, Math.max(1L, expiresIn / 10L));
            cachedToken = token;
            refreshAt = Instant.now().plusSeconds(Math.max(1L, expiresIn - safetySeconds));
            return cachedToken;

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while requesting service token", e);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to obtain service access token", e);
        }
    }

    private static String require(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required configuration: " + name);
        }
        return value.trim();
    }
}
