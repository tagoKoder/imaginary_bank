package com.tagokoder.identity.infra.security.cedar;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;

import com.fasterxml.jackson.databind.ObjectMapper;

/** A transport adapter only. The caller MUST verify JWT and resolve ownership from trusted data. */
public final class CedarPdpClient {
    private final HttpClient http;
    private final ObjectMapper mapper;
    private final URI endpoint;
    private final String sharedKey;

    public CedarPdpClient(String baseUrl, String sharedKey) {
        if (baseUrl == null || baseUrl.isBlank() || sharedKey == null || sharedKey.length() < 32) {
            throw new IllegalArgumentException("Cedar PDP endpoint/key missing");
        }
        URI base = URI.create(baseUrl);
        if (!"http".equals(base.getScheme()) && !"https".equals(base.getScheme())) {
            throw new IllegalArgumentException("Unsupported PDP URI scheme");
        }
        this.endpoint = URI.create(baseUrl.replaceAll("/+$", "") + "/authorize");
        this.sharedKey = sharedKey;
        this.mapper = new ObjectMapper();
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    }

    public record Request(String principal, String action, String resource,
                          Map<String, Object> entities, Map<String, Object> context) {
        public Request {
            Objects.requireNonNull(principal, "principal");
            Objects.requireNonNull(action, "action");
            Objects.requireNonNull(resource, "resource");
            Objects.requireNonNull(entities, "entities");
            Objects.requireNonNull(context, "context");
        }
    }
    public record Response(String decision, String reason) {}

    /** Fail closed: transport errors, HTTP errors and malformed responses return false. */
    public boolean isAllowed(Request request) {
        try {
            byte[] body = mapper.writeValueAsBytes(request);
            HttpRequest httpRequest = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json")
                .header("x-pdp-key", sharedKey)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
            HttpResponse<byte[]> response = http.send(httpRequest, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) return false;
            Response result = mapper.readValue(response.body(), Response.class);
            return result != null && "ALLOW".equals(result.decision());
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            return false;
        }
    }
}
