package io.github.joe830507.mercato.iam.internal.account;

import io.github.joe830507.mercato.iam.api.ActorRealm;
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

    private final AccountAdminRepository repository;
    private final AdminOperations operations;
    private final AccountLocks locks;
    private final KeycloakSyncRequests syncRequests;
    private final AuditLogWriter auditLogWriter;
    private final Clock clock;
    private final Map<StatusChange, Counter> changedCounters = new EnumMap<>(StatusChange.class);

    AccountAdminService(
            AccountAdminRepository repository,
            AdminOperations operations,
            AccountLocks locks,
            KeycloakSyncRequests syncRequests,
            AuditLogWriter auditLogWriter,
            Clock clock,
            MeterRegistry meterRegistry
    ) {
        this.repository = repository;
        this.operations = operations;
        this.locks = locks;
        this.syncRequests = syncRequests;
        this.auditLogWriter = auditLogWriter;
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
        var operation = new AdminOperations.Operation(
                change.auditAction, Set.of(change.permission), accountId, actor, reason);
        Outcome outcome = operations.run(operation, () -> changeInTransaction(change, operation));
        if (outcome.changed()) {
            changedCounters.get(change).increment();
        }
        return outcome.account();
    }

    private record Outcome(AccountDetail account, boolean changed) {
    }

    private Outcome changeInTransaction(StatusChange change, AdminOperations.Operation operation) {
        String accountId = operation.accountId();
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
        operations.requireStillAuthorized(operation, account);

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (!repeated) {
            repository.updateStatus(accountId, change.to, now);
            auditLogWriter.recordSuccess(operation.auditEntry()
                    .beforeState(AdminOperations.state(account.status(), account.version()))
                    .afterState(AdminOperations.state(change.to, account.version() + 1))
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
    public void requestSync(SyncOperation request, String accountId, AuthenticatedActor actor, String reason) {
        var operation = new AdminOperations.Operation(
                request.auditAction, Set.of(request.permission), accountId, actor, reason);
        operations.run(operation, () -> {
            LockedAccount account = locks.lockForSyncRequest(accountId)
                    .orElseThrow(() -> new AccountOperationRejectedException(Code.NOT_FOUND, null));
            if (account.status() != AccountStatus.ACTIVE
                    || (request.staffOnly && account.realm() != ActorRealm.STAFF)) {
                throw new AccountOperationRejectedException(Code.INVALID_STATUS_TRANSITION, account);
            }
            operations.requireStillAuthorized(operation, account);
            syncRequests.request(accountId, request.action, clock.instant());
            auditLogWriter.recordSuccess(operation.auditEntry().build());
            return null;
        });
    }
}
