
package com.tagokoder.identity.infra.config;

import java.net.URI;
import java.util.Locale;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import com.tagokoder.identity.application.IdentityKycStorageProperties;
import com.tagokoder.identity.domain.port.out.KycPresignedStoragePort;
import com.tagokoder.identity.infra.out.storage.S3PresignedKycStorage;

import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

@Configuration
@EnableConfigurationProperties(IdentityKycStorageProperties.class)
public class KycConfig {

    private static final S3Configuration PATH_STYLE =
            S3Configuration.builder()
                    .pathStyleAccessEnabled(true)
                    .build();

    private static boolean isLocal(Environment environment) {
        return environment.matchesProfiles("local");
    }

    private static URI requiredLocalEndpoint(
            String value,
            String name) {

        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is required");
        }

        URI uri;

        try {
            uri = URI.create(value.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(
                    "Invalid " + name, ex);
        }

        if (!"http".equalsIgnoreCase(uri.getScheme())
                || uri.getHost() == null
                || uri.getHost().isBlank()
                || uri.getUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {

            throw new IllegalStateException(
                    name + " must be a valid local HTTP endpoint");
        }

        return uri;
    }

    @Bean(destroyMethod = "close")
    public S3Client s3Client(
            IdentityKycStorageProperties props,
            Environment environment,
            @Value("${IDENTITY_S3_INTERNAL_ENDPOINT:http://localstack:4566}")
            String internalEndpoint) {

        var builder = S3Client.builder()
                .region(Region.of(props.getRegion()));

        if (isLocal(environment)) {
            builder.endpointOverride(
                    requiredLocalEndpoint(
                            internalEndpoint,
                            "IDENTITY_S3_INTERNAL_ENDPOINT"))
                    .serviceConfiguration(PATH_STYLE);
        }

        return builder.build();
    }

    @Bean(destroyMethod = "close")
    public S3Presigner s3Presigner(
            IdentityKycStorageProperties props,
            Environment environment,
            @Value("${IDENTITY_S3_BROWSER_ENDPOINT:http://localhost:4566}")
            String browserEndpoint) {

        var builder = S3Presigner.builder()
                .region(Region.of(props.getRegion()));

        if (isLocal(environment)) {
            builder.endpointOverride(
                    requiredLocalEndpoint(
                            browserEndpoint,
                            "IDENTITY_S3_BROWSER_ENDPOINT"))
                    .serviceConfiguration(PATH_STYLE);
        }

        return builder.build();
    }

    @Bean
    public KycPresignedStoragePort kycPresignedStoragePort(
            S3Client s3,
            S3Presigner presigner,
            IdentityKycStorageProperties props) {

        return new S3PresignedKycStorage(
                s3,
                presigner,
                props);
    }
}
