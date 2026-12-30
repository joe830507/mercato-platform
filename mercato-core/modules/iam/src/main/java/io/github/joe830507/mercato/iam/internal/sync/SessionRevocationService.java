package io.github.joe830507.mercato.iam.internal.sync;

import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Lets users end all of their own sessions. The sync worker does it in Keycloak shortly afterwards.
 */
@Service
public class SessionRevocationService {

    static final String SESSIONS_REVOKE_ALL = "SESSIONS_REVOKE_ALL";

    private final KeycloakSyncTaskRepository tasks;
    private final AuditLogWriter auditLogWriter;

    SessionRevocationService(KeycloakSyncTaskRepository tasks, AuditLogWriter auditLogWriter) {
        this.tasks = tasks;
        this.auditLogWriter = auditLogWriter;
    }

    /** Saves the request and its audit entry together, so neither can exist without the other. */
    @Transactional
    public void revokeAll(AuthenticatedActor actor) {
        tasks.requestLogout(actor.accountId());
        auditLogWriter.recordSuccess(AuditLogEntry.builder()
                .actor(actor)
                .action(SESSIONS_REVOKE_ALL)
                .resourceType("account")
                .resourceId(actor.accountId())
                .build());
    }
}
