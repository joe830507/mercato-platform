package io.github.joe830507.mercato.iam.internal.web;

import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.iam.internal.account.SessionRevocationService;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakSyncEnabled;
import java.util.Objects;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Ends all sessions of the caller. {@code 202} promises that this will happen, so the endpoints only exist while
 * the Keycloak sync is enabled.
 */
@RestController
@Conditional(KeycloakSyncEnabled.class)
public class SessionRevocationController {

    private final SessionRevocationService sessionRevocationService;
    private final ActorContext actorContext;

    public SessionRevocationController(SessionRevocationService sessionRevocationService, ActorContext actorContext) {
        this.sessionRevocationService =
                Objects.requireNonNull(sessionRevocationService, "sessionRevocationService must not be null");
        this.actorContext = Objects.requireNonNull(actorContext, "actorContext must not be null");
    }

    @PostMapping("/api/v1/me/sessions/revoke-all")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize("hasAuthority('" + Permissions.IAM_SELF_REVOKE_SESSIONS + "')")
    public void revokeAllMySessions() {
        sessionRevocationService.revokeAll(actorContext.requireBuyer());
    }

    @PostMapping("/api/v1/admin/me/sessions/revoke-all")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize("hasAuthority('" + Permissions.IAM_SELF_REVOKE_SESSIONS + "')")
    public void revokeAllMyStaffSessions() {
        sessionRevocationService.revokeAll(actorContext.requireStaff());
    }
}
