package io.github.joe830507.mercato.iam.internal.account;

import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.internal.account.AccountOperationRejectedException.Code;
import io.github.joe830507.mercato.iam.internal.security.LogSanitizer;
import io.github.joe830507.mercato.iam.internal.security.MercatoAccessDeniedHandler;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * What changes that use {@link AccountLocks} have in common: the transaction, the audit entry if they are refused, and
 * the second look at the administrator.
 */
@Component
class AdminChanges {

    private static final Logger log = LoggerFactory.getLogger(AdminChanges.class);

    private final AccountRepository accounts;
    private final AuditLogWriter auditLogWriter;
    private final TransactionTemplate transaction;
    private final Counter auditWriteFailedCounter;

    AdminChanges(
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
     * @param action audit action, for the log only
     * @param target id of what is changed, for the log only
     * @throws AccountLockTimeoutException if a lock was not free in time (HTTP 503); everything is rolled back
     */
    <T> T inTransaction(String action, String target, String correlationId, Supplier<T> change) {
        try {
            return transaction.execute(status -> change.get());
        } catch (PessimisticLockingFailureException ex) {
            log.warn("{} gave up waiting for a lock (target={}, correlation_id={})",
                    action, LogSanitizer.sanitize(target), LogSanitizer.sanitize(correlationId));
            throw new AccountLockTimeoutException(ex);
        }
    }

    /**
     * Records a {@code DENIED} entry if the operation is refused, then rethrows. The entry has its own transaction,
     * so put {@link #inTransaction} inside the operation, never around this call: the locks must be released first.
     */
    <T> T auditingRejections(
            Function<AccountOperationRejectedException, AuditLogEntry> deniedEntry, Supplier<T> operation) {
        try {
            return operation.get();
        } catch (AccountOperationRejectedException ex) {
            recordDeniedSafely(deniedEntry.apply(ex));
            throw ex;
        }
    }

    /**
     * Call this once the locks are held: the administrator may have been disabled, or lost a permission, while this
     * request waited.
     *
     * @param permissions all of them are required
     * @param account     the account being changed, or {@code null} if there is none
     */
    void requireStillAuthorized(
            AuthenticatedActor actor, Set<String> permissions, AccountLocks.LockedAccount account) {
        Optional<AccountAuthorization> current = accounts.findAuthorization(actor.accountId(), actor.realm());
        if (current.isPresent() && !current.get().isActive()) {
            throw new AccountOperationRejectedException(Code.ACCOUNT_NOT_ACTIVE, account);
        }
        if (current.isEmpty() || !current.get().permissions().containsAll(permissions)) {
            throw new AccountOperationRejectedException(Code.FORBIDDEN, account);
        }
    }

    private void recordDeniedSafely(AuditLogEntry entry) {
        try {
            auditLogWriter.recordDenied(entry);
        } catch (RuntimeException ex) {
            auditWriteFailedCounter.increment();
            log.error(
                    "AUDIT_WRITE_FAILURE: failed to persist DENIED audit log for {} (target={}, actor={}, correlation_id={})",
                    entry.action(),
                    LogSanitizer.sanitize(entry.resourceId()),
                    LogSanitizer.sanitize(entry.actorId()),
                    LogSanitizer.sanitize(entry.correlationId()),
                    ex
            );
        }
    }
}
