
package com.tagokoder.account.infra.config;

import java.net.URI;
import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public class PropsSanityCheck implements ApplicationRunner {

    private static final Logger log =
            LoggerFactory.getLogger(PropsSanityCheck.class);

    private final AppProps props;
    private final Environment springEnvironment;
    private final String appEnv;
    private final String authzMode;
    private final String cedarUrl;
    private final String cedarKey;

    public PropsSanityCheck(
            AppProps props,
            Environment springEnvironment,
            @Value("${app.env:}") String appEnv,
            @Value("${AUTHZ_MODE:}") String authzMode,
            @Value("${CEDAR_PDP_URL:}") String cedarUrl,
            @Value("${PDP_SHARED_KEY:}") String cedarKey) {

        this.props = props;
        this.springEnvironment = springEnvironment;
        this.appEnv = normalize(appEnv);
        this.authzMode = normalize(authzMode);
        this.cedarUrl = cedarUrl == null ? "" : cedarUrl.trim();
        this.cedarKey = cedarKey == null ? "" : cedarKey.trim();
    }

    @Override
    public void run(ApplicationArguments args) {

        if (!appEnv.equals("local")
                && !appEnv.equals("dev")
                && !appEnv.equals("prod")) {
            throw new IllegalStateException(
                    "APP_ENV must be local, dev or prod");
        }

        if (appEnv.equals("local")) {
            requireProfile("local");
            requireMode("cedar");

            requireNonBlank(cedarUrl, "CEDAR_PDP_URL");
            requireNonBlank(cedarKey, "PDP_SHARED_KEY");

            URI uri;
            try {
                uri = URI.create(cedarUrl);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException(
                        "Invalid CEDAR_PDP_URL", e);
            }

            if (!"http".equalsIgnoreCase(uri.getScheme())
                    || uri.getHost() == null
                    || uri.getHost().isBlank()) {
                throw new IllegalStateException(
                        "Local Cedar URL must be a valid HTTP URL");
            }

        } else {
            if (springEnvironment.matchesProfiles("local")) {
                throw new IllegalStateException(
                        "Local Spring profile cannot be used in AWS");
            }

            requireMode("aws");

            requireNonBlank(
                    props.aws().avpPolicyStoreId(),
                    "AVP_POLICY_STORE_ID");

            if (props.aws().avpPolicyStoreId()
                    .startsWith("ps-xxxx")) {
                throw new IllegalStateException(
                        "Placeholder AVP_POLICY_STORE_ID");
            }
        }

        requireNonBlank(
                props.security().issuerUri(),
                "OIDC_ISSUER / COGNITO_ISSUER_URI");

        requireNonBlank(
                props.security().audience(),
                "OIDC_AUDIENCE / COGNITO_AUDIENCE");

        requireNonBlank(
                props.aws().auditBusName(),
                "AUDIT_BUS_NAME");

        boolean sqsEnabled = springEnvironment.getProperty("messaging.sqs.enabled", Boolean.class, false);
        String queueUrl = props.aws().ledgerEventsQueueUrl();
        boolean queueConfigured = queueUrl != null && !queueUrl.isBlank();
        log.info("LEDGER_CONSUMER stage=config enabled={} queueConfigured={}", sqsEnabled, queueConfigured);
        if (sqsEnabled && !queueConfigured) {
            throw new IllegalStateException("Ledger SQS consumer enabled but queue URL missing");
        }

        log.info("==== Account configuration ====");
        log.info("app.env: {}", appEnv);
        log.info("authz.mode: {}", authzMode);
        log.info(
                "spring.profiles.local: {}",
                springEnvironment.matchesProfiles("local"));
        log.info(
                "security.issuer: {}",
                props.security().issuerUri());
        log.info(
                "security.audience.configured: true");
        log.info(
                "audit.eventbus: {}",
                props.aws().auditBusName());

        if (appEnv.equals("local")) {
            log.info("Authorization backend: Cedar PDP");
        } else {
            log.info("Authorization backend: AWS AVP");
        }

        log.info("================================");
    }

    private void requireProfile(String profile) {
        if (!springEnvironment.matchesProfiles(profile)) {
            throw new IllegalStateException(
                    "Missing required Spring profile: " + profile);
        }
    }

    private void requireMode(String expected) {
        if (!authzMode.equals(expected)) {
            throw new IllegalStateException(
                    "APP_ENV=" + appEnv
                    + " requires AUTHZ_MODE=" + expected
                    + ", received: " + authzMode);
        }
    }

    private static void requireNonBlank(
            String value, String name) {

        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "Missing required configuration: " + name);
        }
    }

    private static String normalize(String value) {
        return value == null
                ? ""
                : value.trim().toLowerCase(Locale.ROOT);
    }
}
