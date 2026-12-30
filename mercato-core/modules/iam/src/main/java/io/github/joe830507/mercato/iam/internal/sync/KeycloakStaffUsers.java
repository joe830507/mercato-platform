package io.github.joe830507.mercato.iam.internal.sync;

import io.github.joe830507.mercato.iam.internal.security.IamSecurityProperties;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Adds new staff to Keycloak, disabled (section 5.4 of the IAM design). The only call to Keycloak that a request
 * waits for: the account id is Keycloak's user id, so the user has to exist first.
 */
@Component
@EnableConfigurationProperties(KeycloakSyncProperties.class)
public class KeycloakStaffUsers {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final List<String> REQUIRED_ACTIONS = List.of("UPDATE_PASSWORD", "CONFIGURE_TOTP");
    private static final Logger log = LoggerFactory.getLogger(KeycloakStaffUsers.class);

    /**
     * @param accountId empty if the email is taken by a user Keycloak does not find by email
     * @param unused    disabled and without credentials: either new, or left behind by an attempt that did not
     *                  finish. The caller still has to check that no account has this id.
     */
    public record StaffUser(String accountId, boolean unused) {
    }

    /** {@code null} without a client secret, so that the application starts when it needs none of this. */
    private final KeycloakAdminClient keycloak;

    KeycloakStaffUsers(ObjectMapper json, IamSecurityProperties security, KeycloakSyncProperties properties) {
        String secret = properties.staffClientSecret();
        this.keycloak = secret == null || secret.isBlank() ? null : new KeycloakAdminClient(
                json, security.getStaff().getIssuerUri(), properties.clientId(), secret);
    }

    /**
     * Returns the user with this email, adding one if there is none. Never called in a transaction, which would keep
     * its connection and locks while Keycloak answers.
     *
     * @throws InvalidEmailException        if Keycloak does not accept the email
     * @throws KeycloakUnavailableException if Keycloak fails or does not answer in time
     */
    @Transactional(propagation = Propagation.NEVER)
    public StaffUser findOrCreateDisabled(String email) {
        if (keycloak == null) {
            log.error("Cannot add staff to Keycloak: mercato.iam.sync.staff-client-secret is not set");
            throw new KeycloakUnavailableException("mercato.iam.sync.staff-client-secret is not set", null);
        }
        try {
            KeycloakAdminClient.Users users = keycloak.openUsers(System.nanoTime() + TIMEOUT.toNanos());
            Optional<String> created = users.createDisabled(email, REQUIRED_ACTIONS);
            if (created.isPresent()) {
                return new StaffUser(created.get(), true);
            }
            return users.findByEmail(email)
                    .map(user -> new StaffUser(
                            user.accountId(), !user.isEnabled() && user.credentialTypes().isEmpty()))
                    .orElseGet(() -> new StaffUser("", false));
        } catch (KeycloakSyncException ex) {
            log.atLevel(ex.needsAttention() ? Level.ERROR : Level.WARN)
                    .log("Could not add staff to Keycloak: error={}", ex.getMessage());
            throw new KeycloakUnavailableException("Keycloak failed: " + ex.getMessage(), ex);
        }
    }
}
