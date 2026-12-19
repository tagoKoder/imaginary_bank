
package com.tagokoder.identity.infra.security;

import java.time.Duration;
import java.time.Instant;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.reactive.function.client.WebClient;

@Component
public final class ServiceAccessTokenProvider {

    private static final Duration REQUEST_TIMEOUT =
            Duration.ofSeconds(15);

    private final WebClient client;
    private final String tokenUrl;
    private final String clientId;
    private final String clientSecret;
    private final String scope;

    private String cachedToken;
    private Instant refreshAt = Instant.EPOCH;

    public ServiceAccessTokenProvider(
            WebClient.Builder webClientBuilder,
            @Value("${identity.m2m.token-url:}") String tokenUrl,
            @Value("${identity.m2m.client-id:}") String clientId,
            @Value("${identity.m2m.client-secret:}") String clientSecret,
            @Value("${identity.m2m.scope:}") String scope) {

        this.client = webClientBuilder.build();

        this.tokenUrl = require(
                tokenUrl,
                "identity.m2m.token-url"
        );

        this.clientId = require(
                clientId,
                "identity.m2m.client-id"
        );

        this.clientSecret = require(
                clientSecret,
                "identity.m2m.client-secret"
        );

        this.scope = scope == null
                ? ""
                : scope.trim();
    }

    /**
     * Obtiene un access token M2M mediante OAuth2
     * Client Credentials.
     *
     * El token pertenece al servicio Identity,
     * no al usuario autenticado en Angular.
     *
     * Se utiliza para llamadas internas autorizadas
     * hacia Account y otros microservicios.
     */
    public synchronized String getAccessToken() {

        Instant now = Instant.now();

        // Reutilizar un token que todavía sea válido.
        if (cachedToken != null &&
                !cachedToken.isBlank() &&
                now.isBefore(refreshAt)) {

            return cachedToken;
        }

        // Construir la petición OAuth2.
        var form = new LinkedMultiValueMap<String, String>();

        form.add(
                "grant_type",
                "client_credentials"
        );

        if (!scope.isBlank()) {
            form.add("scope", scope);
        }

        // Solicitar el token usando las credenciales
        // M2M configuradas para Identity.
        //
        // Se utiliza un DTO tipado compatible con el
        // decoder Jackson 3 de Spring Boot 4.
        TokenResponse response = client.post()
                .uri(tokenUrl)
                .headers(headers ->
                        headers.setBasicAuth(
                                clientId,
                                clientSecret
                        )
                )
                .contentType(
                        MediaType.APPLICATION_FORM_URLENCODED
                )
                .accept(
                        MediaType.APPLICATION_JSON
                )
                .bodyValue(form)
                .retrieve()
                .bodyToMono(TokenResponse.class)
                .block(REQUEST_TIMEOUT);

        // Verificar que Keycloak respondió.
        if (response == null) {
            throw new IllegalStateException(
                    "Empty OAuth2 token response"
            );
        }

        // Validar el access token.
        String token = response.access_token();

        if (token == null || token.isBlank()) {
            throw new IllegalStateException(
                    "OAuth2 response has no access token"
            );
        }

        // Validar el tipo de token.
        String tokenType = response.token_type();

        if (tokenType == null ||
                !"Bearer".equalsIgnoreCase(tokenType)) {

            throw new IllegalStateException(
                    "OAuth2 response has an invalid token type"
            );
        }

        // Validar la expiración.
        Long expiresInValue = response.expires_in();

        if (expiresInValue == null ||
                expiresInValue <= 0) {

            throw new IllegalStateException(
                    "OAuth2 response has an invalid expiration"
            );
        }

        long expiresIn = expiresInValue;

        // Renovar antes de que expire.
        //
        // Para tokens de duración normal:
        // adelantamos la renovación hasta 30 segundos.
        //
        // Para tokens cortos:
        // utilizamos un margen proporcional.
        long refreshMargin = Math.min(
                30L,
                Math.max(1L, expiresIn / 10L)
        );

        long refreshSeconds = Math.max(
                1L,
                expiresIn - refreshMargin
        );

        // Almacenar únicamente el token válido.
        cachedToken = token;
        refreshAt = Instant.now()
                .plusSeconds(refreshSeconds);

        return cachedToken;
    }

    /**
     * Verifica propiedades obligatorias.
     * No imprime secretos ni valores sensibles.
     */
    private static String require(
            String value,
            String name) {

        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "Missing required configuration: " + name
            );
        }

        return value.trim();
    }

    /**
     * Respuesta estándar del token endpoint OAuth2.
     *
     * Jackson 3 puede deserializar este record
     * sin depender del JsonNode de Jackson 2.
     *
     * Los nombres coinciden con los campos JSON
     * que devuelve Keycloak.
     */
    private record TokenResponse(
            String access_token,
            String token_type,
            Long expires_in
    ) {
    }
}
