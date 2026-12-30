package io.github.joe830507.mercato.iam.internal.account;

import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.internal.account.AccountLocks.LockedAccount;
import io.github.joe830507.mercato.iam.internal.account.AccountOperationRejectedException.Code;
import io.github.joe830507.mercato.iam.internal.security.LogSanitizer;
import io.github.joe830507.mercato.iam.internal.security.MercatoAccessDeniedHandler;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** What every change an administrator makes to an account has in common: transaction, authorization and denials. */
@Component
class AdminOperations {

    private static final Logger log = LoggerFactory.getLogger(AdminOperations.class);

    /**
     * @param permissions all of them are required
     * @param accountId   the target
     */
    record Operation(
            String auditAction,
            Set<String> permissions,
            String accountId,
            AuthenticatedActor actor,
            String reason
    ) {

        AuditLogEntry.Builder auditEntry() {
            return AuditLogEntry.builder()
                    .actor(actor)
                    .action(auditAction)
                    .resourceType("account")
                    .resourceId(accountId.isBlank() ? "unknown" : accountId)
                    .reason(reason);
        }
    }

    private final AccountRepository accounts;
    private final AuditLogWriter auditLogWriter;
    private final TransactionTemplate transaction;
    private final Counter auditWriteFailedCounter;

    AdminOperations(
            AccountRepository accounts,
            AuditLogWriter auditLogWriter,
            PlatformTransactionManager transactionManager,
            MeterRegistry meterRegistry
    ) {
        this.accounts = accounts;
        this.auditLogWriter = auditLogWriter;
        this.transaction = new TransactionTemplate(transactionManager);
        this.auditWriteFailedCounter = Counter.builder(MercatoAccessDeniedHandler.AUDIT_WRITE_FAILED_METRIC)
                .description("Total number of failed audit log writes")
                .register(meterRegistry);
    }

    /**
     * Runs the change in one transaction.
     *
     * @throws AccountOperationRejectedException after recording the denial in its own transaction
     * @throws AccountLockTimeoutException       if a lock was not free in time; nothing is audited
     */
    <T> T run(Operation operation, Supplier<T> change) {
        try {
            return transaction.execute(status -> change.get());
        } catch (AccountOperationRejectedException ex) {
            // The transaction is over, so this never holds the locks or a second connection.
            recordDeniedSafely(operation, ex);
            throw ex;
        } catch (PessimisticLockingFailureException ex) {
            log.warn("{} gave up waiting for a lock (account={}, correlation_id={})",
                    operation.auditAction(),
                    LogSanitizer.sanitize(operation.accountId()),
                    LogSanitizer.sanitize(operation.actor().correlationId()));
            throw new AccountLockTimeoutException(ex);
        }
    }

    /**
     * The administrator may have been disabled, or lost a permission, while this request waited for the lock.
     *
     * @param target for the audit entry; {@code null} if it does not exist yet
     */
    void requireStillAuthorized(Operation operation, LockedAccount target) {
        AuthenticatedActor actor = operation.actor();
        Optional<AccountAuthorization> current = accounts.findAuthorization(actor.accountId(), actor.realm());
        if (current.isPresent() && !current.get().isActive()) {
            throw new AccountOperationRejectedException(Code.ACCOUNT_NOT_ACTIVE, target);
        }
        if (current.isEmpty() || !current.get().permissions().containsAll(operation.permissions())) {
            throw new AccountOperationRejectedException(Code.FORBIDDEN, target);
        }
    }

    static Map<String, Object> state(AccountStatus status, long version) {
        return Map.of("status", status.name(), "version", version);
    }

    private void recordDeniedSafely(Operation operation, AccountOperationRejectedException rejection) {
        LockedAccount account = rejection.account();
        try {
            auditLogWriter.recordDenied(operation.auditEntry()
                    .beforeState(account == null ? null : state(account.status(), account.version()))
                    .metadata(Map.of("errorCode", rejection.code().name()))
                    .build());
        } catch (RuntimeException ex) {
            auditWriteFailedCounter.increment();
            log.error(
                    "AUDIT_WRITE_FAILURE: failed to persist DENIED audit log for {} (account={}, actor={}, correlation_id={})",
                    operation.auditAction(),
                    LogSanitizer.sanitize(operation.accountId()),
                    LogSanitizer.sanitize(operation.actor().accountId()),
                    LogSanitizer.sanitize(operation.actor().correlationId()),
                    ex
            );
        }
    }
}
