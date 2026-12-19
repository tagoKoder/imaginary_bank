package com.tagokoder.account.infra.config;

import java.net.URI;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.verifiedpermissions.VerifiedPermissionsClient;

@Configuration
public class AwsClientsConfig {
    private static boolean local(AppProps props) {
        return "local".equalsIgnoreCase(props.env());
    }

    @Bean
    AwsCredentialsProvider awsCredentialsProvider() {
        return DefaultCredentialsProvider.create();
    }

    @Bean
    VerifiedPermissionsClient verifiedPermissionsClient(AppProps props,
            AwsCredentialsProvider credentials) {
        return VerifiedPermissionsClient.builder()
                .region(Region.of(props.aws().region()))
                .credentialsProvider(credentials)
                .build();
    }

    @Bean
    EventBridgeClient eventBridgeClient(AppProps props,
            AwsCredentialsProvider credentials) {
        var builder = EventBridgeClient.builder()
                .region(Region.of(props.aws().region()))
                .credentialsProvider(credentials);
        if (local(props)) {
            builder.endpointOverride(URI.create("http://localstack:4566"));
        }
        return builder.build();
    }

    @Bean
    SqsClient sqsClient(AppProps props, AwsCredentialsProvider credentials) {
        var builder = SqsClient.builder()
                .region(Region.of(props.aws().region()))
                .credentialsProvider(credentials);
        if (local(props)) {
            builder.endpointOverride(URI.create("http://localstack:4566"));
        }
        return builder.build();
    }
}
