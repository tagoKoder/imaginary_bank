package com.tagokoder.account.infra.security.cedar;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Transport adapter for the local Cedar PDP.
 *
 * The caller must validate the JWT and construct trusted principal/resource
 * attributes. An error or malformed PDP response always results in DENY.
 */
public final class CedarPdpClient {
    private static final Logger log = LoggerFactory.getLogger(CedarPdpClient.class);

    private final HttpClient http;
    private final ObjectMapper mapper;
    private final URI endpoint;
    private final String sharedKey;

    public CedarPdpClient(String baseUrl, String sharedKey) {
        if (baseUrl == null || baseUrl.isBlank() ||
                sharedKey == null || sharedKey.length() < 32) {
            throw new IllegalArgumentException("Cedar PDP endpoint/key missing");
        }
        URI base = URI.create(baseUrl);
        if (!"http".equals(base.getScheme()) &&
                !"https".equals(base.getScheme())) {
            throw new IllegalArgumentException("Unsupported PDP URI scheme");
        }
        this.endpoint = URI.create(baseUrl.replaceAll("/+$", "") + "/authorize");
        this.sharedKey = sharedKey;
        this.mapper = new ObjectMapper();
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    /**
     * Keeps the current caller interface: entities is a map with the
     * single key "entities", whose value is a Cedar entity JSON array.
     */
    public record Request(
            String principal,
            String action,
            String resource,
            Map<String, Object> entities,
            Map<String, Object> context) {
        public Request {
            Objects.requireNonNull(principal, "principal");
            Objects.requireNonNull(action, "action");
            Objects.requireNonNull(resource, "resource");
            Objects.requireNonNull(entities, "entities");
            Objects.requireNonNull(context, "context");
        }
    }

    public record Response(String decision, String reason) {}

    /** Returns false on any HTTP/transport/serialization/evaluator failure. */
    public boolean isAllowed(Request request) {
        try {
            Object cedarEntities = request.entities().get("entities");
            if (!(cedarEntities instanceof java.util.List<?>)) {
                log.warn("CEDAR_DENY reason=invalid_entities_envelope");
                return false;
            }

            // Rust DecisionRequest expects entities: [...], not
            // entities: {"entities": [...]}.
            byte[] body = mapper.writeValueAsBytes(Map.of(
                    "principal", request.principal(),
                    "action", request.action(),
                    "resource", request.resource(),
                    "entities", cedarEntities,
                    "context", request.context()
            ));

            HttpRequest httpRequest = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofSeconds(3))
                    .header("Content-Type", "application/json")
                    .header("x-pdp-key", sharedKey)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build();

            HttpResponse<byte[]> response = http.send(
                    httpRequest, HttpResponse.BodyHandlers.ofByteArray());

            if (response.statusCode() != 200) {
                log.warn("CEDAR_DENY reason=pdp_http_error status={}", response.statusCode());
                return false;
            }

            Response result = mapper.readValue(response.body(), Response.class);
            if (result == null || result.decision() == null) {
                log.warn("CEDAR_DENY reason=invalid_pdp_response");
                return false;
            }
            if (!"ALLOW".equals(result.decision())) {
                log.warn("CEDAR_DENY reason={} action={}",
                        result.reason() == null ? "unspecified" : result.reason(),
                        request.action());
                return false;
            }
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("CEDAR_DENY reason=interrupted");
            return false;
        } catch (Exception ex) {
            log.warn("CEDAR_DENY reason=client_error type={}",
                    ex.getClass().getSimpleName());
            return false;
        }
    }
}
