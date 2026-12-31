package io.github.joe830507.mercato.iam.internal.sync;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.internal.security.AuthorizationSource;
import io.github.joe830507.mercato.iam.internal.security.IamSecurityProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.Map;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/** Starts the Keycloak sync only with {@code mercato.iam.sync.enabled=true}. */
@Configuration(proxyBeanMethods = false)
@Conditional(KeycloakSyncEnabled.class)
@EnableConfigurationProperties(KeycloakSyncProperties.class)
class KeycloakSyncConfiguration {

    @Bean
    KeycloakSyncWorker keycloakSyncWorker(
            KeycloakSyncTaskRepository tasks,
            KeycloakSyncProperties properties,
            IamSecurityProperties security,
            ObjectMapper objectMapper,
            Clock clock,
            MeterRegistry meterRegistry
    ) {
        // With another source the database does not decide who has access, so it must not overwrite Keycloak.
        if (security.getAuthorizationSource() != AuthorizationSource.DATABASE) {
            throw new IllegalStateException(
                    "mercato.iam.sync.enabled requires mercato.security.authorization-source=database");
        }
        requireText(properties.clientId(), "client-id");
        requireText(properties.buyerClientSecret(), "buyer-client-secret");
        requireText(properties.staffClientSecret(), "staff-client-secret");
        return new KeycloakSyncWorker(
                tasks,
                Map.of(
                        ActorRealm.BUYER, new KeycloakAdminClient(objectMapper, security.getBuyer().getIssuerUri(),
                                properties.clientId(), properties.buyerClientSecret()),
                        ActorRealm.STAFF, new KeycloakAdminClient(objectMapper, security.getStaff().getIssuerUri(),
                                properties.clientId(), properties.staffClientSecret())
                ),
                properties.pollInterval(),
                properties.staffSetupRedirectUri(),
                clock,
                meterRegistry
        );
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("mercato.iam.sync." + name + " is required for the Keycloak sync");
        }
    }
}
