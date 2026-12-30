package io.github.joe830507.mercato.iam.internal.account;

import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.internal.security.LogSanitizer;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakSyncRequests;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Lets users end all of their own sessions. The sync worker does it in Keycloak shortly afterwards.
 */
@Service
public class SessionRevocationService {

    private static final String SESSIONS_REVOKE_ALL = "SESSIONS_REVOKE_ALL";
    private static final Logger log = LoggerFactory.getLogger(SessionRevocationService.class);

    private final AccountLocks locks;
    private final KeycloakSyncRequests syncRequests;
    private final AuditLogWriter auditLogWriter;
    private final TransactionTemplate transaction;
    private final Clock clock;

    SessionRevocationService(
            AccountLocks locks,
            KeycloakSyncRequests syncRequests,
            AuditLogWriter auditLogWriter,
            PlatformTransactionManager transactionManager,
            Clock clock
    ) {
        this.locks = locks;
        this.syncRequests = syncRequests;
        this.auditLogWriter = auditLogWriter;
        this.transaction = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /**
     * Saves the request and its audit entry together, so neither can exist without the other.
     *
     * @throws AccountLockTimeoutException if the account was not free in time; nothing is saved
     */
    public void revokeAll(AuthenticatedActor actor) {
        try {
            transaction.executeWithoutResult(status -> {
                locks.lockForSyncRequest(actor.accountId());
                syncRequests.request(actor.accountId(), KeycloakSyncRequests.Action.LOGOUT, clock.instant());
                auditLogWriter.recordSuccess(AuditLogEntry.builder()
                        .actor(actor)
                        .action(SESSIONS_REVOKE_ALL)
                        .resourceType("account")
                        .resourceId(actor.accountId())
                        .build());
            });
        } catch (PessimisticLockingFailureException ex) {
            log.warn("{} gave up waiting for a lock (account={}, correlation_id={})",
                    SESSIONS_REVOKE_ALL,
                    LogSanitizer.sanitize(actor.accountId()),
                    LogSanitizer.sanitize(actor.correlationId()));
            throw new AccountLockTimeoutException(ex);
        }
    }
}
