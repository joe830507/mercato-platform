package io.github.joe830507.mercato.iam.internal.account;

import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakSyncRequests;
import java.time.Clock;
import org.springframework.stereotype.Service;

/**
 * Lets users end all of their own sessions. The sync worker does it in Keycloak shortly afterwards.
 */
@Service
public class SessionRevocationService {

    private static final String SESSIONS_REVOKE_ALL = "SESSIONS_REVOKE_ALL";

    private final AccountLocks locks;
    private final KeycloakSyncRequests syncRequests;
    private final AuditLogWriter auditLogWriter;
    private final AdminChanges changes;
    private final Clock clock;

    SessionRevocationService(
            AccountLocks locks,
            KeycloakSyncRequests syncRequests,
            AuditLogWriter auditLogWriter,
            AdminChanges changes,
            Clock clock
    ) {
        this.locks = locks;
        this.syncRequests = syncRequests;
        this.auditLogWriter = auditLogWriter;
        this.changes = changes;
        this.clock = clock;
    }

    /**
     * Saves the request and its audit entry together, so neither can exist without the other.
     *
     * @throws AccountLockTimeoutException if the account was not free in time; nothing is saved
     */
    public void revokeAll(AuthenticatedActor actor) {
        changes.inTransaction(SESSIONS_REVOKE_ALL, actor.accountId(), actor.correlationId(), () -> {
            locks.lockForOwnSessions(actor.accountId());
            syncRequests.request(actor.accountId(), KeycloakSyncRequests.Action.LOGOUT, clock.instant());
            auditLogWriter.recordSuccess(AuditLogEntry.builder()
                    .actor(actor)
                    .action(SESSIONS_REVOKE_ALL)
                    .resourceType("account")
                    .resourceId(actor.accountId())
                    .build());
            return null;
        });
    }
}
