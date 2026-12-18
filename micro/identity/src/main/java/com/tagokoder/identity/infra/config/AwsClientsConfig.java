package com.tagokoder.identity.infra.config;

import java.net.URI;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.tagokoder.identity.application.AppProps;

import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.verifiedpermissions.VerifiedPermissionsClient;

@Configuration
public class AwsClientsConfig {

    private static boolean local(AppProps props) {
        return "local".equalsIgnoreCase(props.env());
    }

    @Bean
    VerifiedPermissionsClient verifiedPermissionsClient(AppProps props) {
        // AVP is the production authorization backend. Never point it to LocalStack.
        return VerifiedPermissionsClient.builder()
                .region(Region.of(props.aws().region()))
                .build();
    }

    @Bean
    EventBridgeClient eventBridgeClient(AppProps props) {
        var builder = EventBridgeClient.builder()
                .region(Region.of(props.aws().region()));
        if (local(props)) {
            builder.endpointOverride(URI.create("http://localstack:4566"));
        }
        return builder.build();
    }
}
