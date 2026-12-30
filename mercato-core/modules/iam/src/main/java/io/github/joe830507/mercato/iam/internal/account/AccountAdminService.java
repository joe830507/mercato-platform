package io.github.joe830507.mercato.iam.internal.account;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.internal.account.AccountDetail.Warning;
import io.github.joe830507.mercato.iam.internal.account.AccountLocks.LockedAccount;
import io.github.joe830507.mercato.iam.internal.account.AccountOperationRejectedException.Code;
import io.github.joe830507.mercato.iam.internal.security.LogSanitizer;
import io.github.joe830507.mercato.iam.internal.security.MercatoAccessDeniedHandler;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakSyncRequests;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Lists accounts and changes their status on behalf of an administrator. */
@Service
public class AccountAdminService {

    public static final String STATUS_CHANGED_METRIC = "mercato_iam_account_status_changed_total";

    private static final Logger log = LoggerFactory.getLogger(AccountAdminService.class);
    private static final String RESOURCE_TYPE = "account";

    private final AccountAdminRepository repository;
    private final AccountRepository accounts;
    private final AccountLocks locks;
    private final KeycloakSyncRequests syncRequests;
    private final AuditLogWriter auditLogWriter;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final Map<StatusChange, Counter> changedCounters = new EnumMap<>(StatusChange.class);
    private final Counter auditWriteFailedCounter;

    AccountAdminService(
            AccountAdminRepository repository,
            AccountRepository accounts,
            AccountLocks locks,
            KeycloakSyncRequests syncRequests,
            AuditLogWriter auditLogWriter,
            PlatformTransactionManager transactionManager,
            Clock clock,
            MeterRegistry meterRegistry
    ) {
        this.repository = repository;
        this.accounts = accounts;
        this.locks = locks;
        this.syncRequests = syncRequests;
        this.auditLogWriter = auditLogWriter;
        this.transaction = new TransactionTemplate(transactionManager);
        this.clock = clock;
        for (StatusChange change : StatusChange.values()) {
            changedCounters.put(change, Counter.builder(STATUS_CHANGED_METRIC)
                    .description("Account status changes made by administrators")
                    .tag("action", change.auditAction)
                    .register(meterRegistry));
        }
        this.auditWriteFailedCounter = Counter.builder(MercatoAccessDeniedHandler.AUDIT_WRITE_FAILED_METRIC)
                .description("Total number of failed audit log writes")
                .register(meterRegistry);
    }

    public List<AccountSummary> find(AccountListQuery query, int limit) {
        return repository.find(query, limit);
    }

    public Optional<AccountDetail> findDetail(String accountId) {
        return repository.findDetail(accountId, clock.instant());
    }

    /**
     * Changes the status, writes the audit entry and requests the Keycloak sync in one transaction. Asking for the
     * status the account already has changes nothing and returns the account.
     *
     * @param reason already validated
     * @throws AccountOperationRejectedException after recording the denial in its own transaction
     * @throws AccountLockTimeoutException       if a lock was not free in time; nothing is audited
     */
    public AccountDetail changeStatus(StatusChange change, String accountId, AuthenticatedActor actor, String reason) {
        Outcome outcome;
        try {
            outcome = transaction.execute(status -> changeInTransaction(change, accountId, actor, reason));
        } catch (AccountOperationRejectedException ex) {
            // The transaction is over, so this never holds the locks or a second connection.
            recordDeniedSafely(change, accountId, actor, reason, ex);
            throw ex;
        } catch (PessimisticLockingFailureException ex) {
            log.warn("{} gave up waiting for a lock (account={}, correlation_id={})",
                    change.auditAction,
                    LogSanitizer.sanitize(accountId),
                    LogSanitizer.sanitize(actor.correlationId()));
            throw new AccountLockTimeoutException(ex);
        }
        if (outcome.changed()) {
            changedCounters.get(change).increment();
        }
        return outcome.account();
    }

    private record Outcome(AccountDetail account, boolean changed) {
    }

    private Outcome changeInTransaction(
            StatusChange change, String accountId, AuthenticatedActor actor, String reason) {
        UUID superAdminRoleId = null;
        Optional<LockedAccount> locked;
        if (change.realm == ActorRealm.STAFF) {
            AccountLocks.StaffLock lock = locks.lockForStaffChange(accountId);
            superAdminRoleId = lock.superAdminRoleId();
            locked = lock.account();
        } else {
            locked = locks.lockForBuyerChange(accountId);
        }
        LockedAccount account = locked.orElseThrow(() -> new AccountOperationRejectedException(Code.NOT_FOUND, null));

        // The account type comes first: enabling an active buyer is an error, not a repeated request.
        boolean repeated = account.status() == change.to;
        if (account.realm() != change.realm || !(repeated || account.status() == change.from)) {
            throw new AccountOperationRejectedException(Code.INVALID_STATUS_TRANSITION, account);
        }
        boolean disablesSuperAdmin = change == StatusChange.DISABLE && !repeated
                && repository.hasRole(accountId, superAdminRoleId);
        if (disablesSuperAdmin && !repository.hasOtherActiveHolder(superAdminRoleId, accountId)) {
            throw new AccountOperationRejectedException(Code.LAST_SUPER_ADMIN, account);
        }
        requireStillAuthorized(actor, change, account);

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (!repeated) {
            repository.updateStatus(accountId, change.to, now);
            auditLogWriter.recordSuccess(auditEntry(change, accountId, actor, reason)
                    .beforeState(state(account.status(), account.version()))
                    .afterState(state(change.to, account.version() + 1))
                    .build());
            syncRequests.request(accountId, KeycloakSyncRequests.Action.LOGOUT, now);
        }
        AccountDetail detail = repository.findDetail(accountId, now).orElseThrow();
        return new Outcome(
                disablesSuperAdmin ? detail.withWarning(Warning.CHECK_REMAINING_SUPER_ADMIN_LOGIN) : detail,
                !repeated);
    }

    /** The administrator may have been disabled, or lost the permission, while this request waited for the lock. */
    private void requireStillAuthorized(AuthenticatedActor actor, StatusChange change, LockedAccount account) {
        Optional<AccountAuthorization> current = accounts.findAuthorization(actor.accountId(), actor.realm());
        if (current.isPresent() && !current.get().isActive()) {
            throw new AccountOperationRejectedException(Code.ACCOUNT_NOT_ACTIVE, account);
        }
        if (current.isEmpty() || !current.get().permissions().contains(change.permission)) {
            throw new AccountOperationRejectedException(Code.FORBIDDEN, account);
        }
    }

    private void recordDeniedSafely(
            StatusChange change,
            String accountId,
            AuthenticatedActor actor,
            String reason,
            AccountOperationRejectedException rejection
    ) {
        LockedAccount account = rejection.account();
        try {
            auditLogWriter.recordDenied(auditEntry(change, accountId, actor, reason)
                    .beforeState(account == null ? null : state(account.status(), account.version()))
                    .metadata(Map.of("errorCode", rejection.code().name()))
                    .build());
        } catch (RuntimeException ex) {
            auditWriteFailedCounter.increment();
            log.error(
                    "AUDIT_WRITE_FAILURE: failed to persist DENIED audit log for {} (account={}, actor={}, correlation_id={})",
                    change.auditAction,
                    LogSanitizer.sanitize(accountId),
                    LogSanitizer.sanitize(actor.accountId()),
                    LogSanitizer.sanitize(actor.correlationId()),
                    ex
            );
        }
    }

    private static AuditLogEntry.Builder auditEntry(
            StatusChange change, String accountId, AuthenticatedActor actor, String reason) {
        return AuditLogEntry.builder()
                .actor(actor)
                .action(change.auditAction)
                .resourceType(RESOURCE_TYPE)
                .resourceId(accountId.isBlank() ? "unknown" : accountId)
                .reason(reason);
    }

    private static Map<String, Object> state(AccountStatus status, long version) {
        return Map.of("status", status.name(), "version", version);
    }
}
