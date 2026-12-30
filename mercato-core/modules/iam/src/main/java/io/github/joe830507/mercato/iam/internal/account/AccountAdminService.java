package io.github.joe830507.mercato.iam.internal.account;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.internal.account.AccountDetail.Warning;
import io.github.joe830507.mercato.iam.internal.account.AccountLocks.LockedAccount;
import io.github.joe830507.mercato.iam.internal.account.AccountOperationRejectedException.Code;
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
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Lists accounts, changes their status and requests syncs on behalf of an administrator. */
@Service
public class AccountAdminService {

    public static final String STATUS_CHANGED_METRIC = "mercato_iam_account_status_changed_total";

    private static final String RESOURCE_TYPE = "account";

    private final AccountAdminRepository repository;
    private final AccountLocks locks;
    private final KeycloakSyncRequests syncRequests;
    private final AuditLogWriter auditLogWriter;
    private final AdminChanges changes;
    private final Clock clock;
    private final Map<StatusChange, Counter> changedCounters = new EnumMap<>(StatusChange.class);

    AccountAdminService(
            AccountAdminRepository repository,
            AccountLocks locks,
            KeycloakSyncRequests syncRequests,
            AuditLogWriter auditLogWriter,
            AdminChanges changes,
            Clock clock,
            MeterRegistry meterRegistry
    ) {
        this.repository = repository;
        this.locks = locks;
        this.syncRequests = syncRequests;
        this.auditLogWriter = auditLogWriter;
        this.changes = changes;
        this.clock = clock;
        for (StatusChange change : StatusChange.values()) {
            changedCounters.put(change, Counter.builder(STATUS_CHANGED_METRIC)
                    .description("Account status changes made by administrators")
                    .tag("action", change.auditAction)
                    .register(meterRegistry));
        }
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
        Outcome outcome = changes.auditingRejections(
                rejection -> deniedEntry(change.auditAction, accountId, actor, reason, rejection),
                () -> changes.inTransaction(change.auditAction, accountId, actor.correlationId(),
                        () -> changeInTransaction(change, accountId, actor, reason)));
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
        changes.requireStillAuthorized(actor, Set.of(change.permission), account);

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (!repeated) {
            repository.updateStatus(accountId, change.to, now);
            auditLogWriter.recordSuccess(auditEntry(change.auditAction, accountId, actor, reason)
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

    /**
     * Has the sync worker do something in Keycloak that does not change the account, and audits the request.
     *
     * @param reason already validated
     * @throws AccountOperationRejectedException after recording the denial in its own transaction
     * @throws AccountLockTimeoutException       if a lock was not free in time; nothing is audited
     */
    public void requestSync(SyncOperation operation, String accountId, AuthenticatedActor actor, String reason) {
        changes.auditingRejections(
                rejection -> deniedEntry(operation.auditAction, accountId, actor, reason, rejection),
                () -> changes.inTransaction(operation.auditAction, accountId, actor.correlationId(), () -> {
                    LockedAccount account = locks.lockForSyncRequest(accountId)
                            .orElseThrow(() -> new AccountOperationRejectedException(Code.NOT_FOUND));
                    if (account.status() != AccountStatus.ACTIVE
                            || (operation.staffOnly && account.realm() != ActorRealm.STAFF)) {
                        throw new AccountOperationRejectedException(Code.INVALID_STATUS_TRANSITION, account);
                    }
                    changes.requireStillAuthorized(actor, Set.of(operation.permission), account);
                    syncRequests.request(accountId, operation.action, clock.instant());
                    auditLogWriter.recordSuccess(
                            auditEntry(operation.auditAction, accountId, actor, reason).build());
                    return null;
                }));
    }

    static AuditLogEntry deniedEntry(
            String action,
            String accountId,
            AuthenticatedActor actor,
            String reason,
            AccountOperationRejectedException rejection
    ) {
        LockedAccount account = rejection.account();
        return auditEntry(action, accountId, actor, reason)
                .beforeState(account == null ? null : state(account.status(), account.version()))
                .metadata(Map.of("errorCode", rejection.code().name()))
                .build();
    }

    static AuditLogEntry.Builder auditEntry(
            String action, String accountId, AuthenticatedActor actor, String reason) {
        return AuditLogEntry.builder()
                .actor(actor)
                .action(action)
                .resourceType(RESOURCE_TYPE)
                .resourceId(accountId.isBlank() ? "unknown" : accountId)
                .reason(reason);
    }

    private static Map<String, Object> state(AccountStatus status, long version) {
        return Map.of("status", status.name(), "version", version);
    }
}
