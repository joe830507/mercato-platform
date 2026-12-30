package io.github.joe830507.mercato.iam.internal.sync;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.internal.security.IamSecurityProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.Map;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/** Starts the Keycloak event pull only with {@code mercato.iam.event-pull.enabled=true}. */
@Configuration(proxyBeanMethods = false)
@Conditional(KeycloakEventPullEnabled.class)
@EnableConfigurationProperties({KeycloakEventPullProperties.class, KeycloakSyncProperties.class})
class KeycloakEventPullConfiguration {

    @Bean
    KeycloakEventPuller keycloakEventPuller(
            KeycloakEventCursorRepository cursors,
            KeycloakEventRecorder recorder,
            KeycloakEventPullProperties properties,
            KeycloakSyncProperties sync,
            IamSecurityProperties security,
            ObjectMapper objectMapper,
            Clock clock,
            MeterRegistry meterRegistry
    ) {
        requireText(properties.clientId(), "event-pull.client-id");
        requireText(properties.buyerClientSecret(), "event-pull.buyer-client-secret");
        requireText(properties.staffClientSecret(), "event-pull.staff-client-secret");
        // Without them our own changes could not be told from those of a person, and audit logs cannot be corrected.
        requireText(sync.clientId(), "sync.client-id");
        requireText(sync.buyerClientSecret(), "sync.buyer-client-secret");
        requireText(sync.staffClientSecret(), "sync.staff-client-secret");
        String buyerIssuer = security.getBuyer().getIssuerUri();
        String staffIssuer = security.getStaff().getIssuerUri();
        return new KeycloakEventPuller(
                cursors,
                recorder,
                Map.of(
                        ActorRealm.BUYER, new KeycloakAdminClient(objectMapper, buyerIssuer,
                                properties.clientId(), properties.buyerClientSecret()),
                        ActorRealm.STAFF, new KeycloakAdminClient(objectMapper, staffIssuer,
                                properties.clientId(), properties.staffClientSecret())
                ),
                Map.of(
                        ActorRealm.BUYER, new KeycloakAdminClient(objectMapper, buyerIssuer,
                                sync.clientId(), sync.buyerClientSecret()),
                        ActorRealm.STAFF, new KeycloakAdminClient(objectMapper, staffIssuer,
                                sync.clientId(), sync.staffClientSecret())
                ),
                properties.pollInterval(),
                clock,
                meterRegistry
        );
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("mercato.iam." + name + " is required for the Keycloak event pull");
        }
    }
}
