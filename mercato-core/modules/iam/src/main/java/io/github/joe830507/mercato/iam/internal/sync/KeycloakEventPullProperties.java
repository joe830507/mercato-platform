package io.github.joe830507.mercato.iam.internal.sync;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings of the Keycloak event pull. Each realm has its own client, which needs {@code view-events} in that realm.
 *
 * @param pollInterval how often each kind of event is pulled, by all instances together
 */
@ConfigurationProperties(prefix = "mercato.iam.event-pull")
record KeycloakEventPullProperties(
        boolean enabled,
        @DefaultValue("mercato-audit-reader") String clientId,
        String buyerClientSecret,
        String staffClientSecret,
        @DefaultValue("30s") Duration pollInterval
) {

    /** Keeps the secrets out of logs. */
    @Override
    public String toString() {
        return "KeycloakEventPullProperties[enabled=" + enabled + ", clientId=" + clientId
                + ", pollInterval=" + pollInterval + "]";
    }
}
