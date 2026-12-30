package io.github.joe830507.mercato.iam.internal.sync;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings of the Keycloak sync. Each realm has its own client, which needs {@code manage-users} in that realm.
 *
 * @param pollInterval how long an idle worker thread waits before it looks for tasks again
 */
@ConfigurationProperties(prefix = "mercato.iam.sync")
record KeycloakSyncProperties(
        boolean enabled,
        @DefaultValue("mercato-iam-sync") String clientId,
        String buyerClientSecret,
        String staffClientSecret,
        @DefaultValue("500ms") Duration pollInterval
) {

    /** Keeps the secrets out of logs. */
    @Override
    public String toString() {
        return "KeycloakSyncProperties[enabled=" + enabled + ", clientId=" + clientId
                + ", pollInterval=" + pollInterval + "]";
    }
}
