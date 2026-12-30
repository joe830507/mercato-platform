package io.github.joe830507.mercato.iam.internal.account;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.iam.internal.account.AccountOperationRejectedException.Code;
import io.github.joe830507.mercato.iam.internal.sync.InvalidEmailException;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakStaffUsers;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakStaffUsers.StaffUser;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakSyncRequests;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Creates staff accounts on behalf of an administrator (section 5.4 of the IAM design). */
@Service
public class StaffAccountService {

    static final String STAFF_ACCOUNT_CREATE = "STAFF_ACCOUNT_CREATE";

    private final AccountAdminRepository repository;
    private final AccountCreator accountCreator;
    private final AccountLocks locks;
    private final AdminChanges changes;
    private final RoleRepository roles;
    private final KeycloakStaffUsers keycloakUsers;
    private final KeycloakSyncRequests syncRequests;
    private final Clock clock;

    StaffAccountService(
            AccountAdminRepository repository,
            AccountCreator accountCreator,
            AccountLocks locks,
            AdminChanges changes,
            RoleRepository roles,
            KeycloakStaffUsers keycloakUsers,
            KeycloakSyncRequests syncRequests,
            Clock clock
    ) {
        this.repository = repository;
        this.accountCreator = accountCreator;
        this.locks = locks;
        this.changes = changes;
        this.roles = roles;
        this.keycloakUsers = keycloakUsers;
        this.syncRequests = syncRequests;
        this.clock = clock;
    }

    /**
     * Adds a disabled Keycloak user, then saves the account, its roles, the audit entry and the sync request in one
     * transaction. The sync worker enables the user and sends the setup email. If the transaction fails, the disabled
     * user stays in Keycloak without any access, and the next attempt uses it.
     *
     * @param reason already validated
     * @throws InvalidFieldException             if a role or the email is not acceptable; nothing was changed
     * @throws AccountOperationRejectedException after recording the denial in its own transaction
     * @throws AccountLockTimeoutException       if a lock was not free in time; nothing is audited
     */
    public AccountDetail create(NewStaffAccount request, AuthenticatedActor actor, String reason) {
        List<String> roleCodes = roleCodes(request.roleIds());
        // Keycloak stores emails in lower case.
        String email = request.email().toLowerCase(Locale.ROOT);
        StaffUser user = findOrCreateDisabled(email);

        String accountId = user.accountId();
        return changes.auditingRejections(
                rejection -> AccountAdminService.deniedEntry(
                        STAFF_ACCOUNT_CREATE, accountId, actor, reason, rejection),
                () -> changes.inTransaction(STAFF_ACCOUNT_CREATE, accountId, actor.correlationId(), () -> {
                    locks.lockSuperAdminRole();
                    changes.requireStillAuthorized(
                            actor, Set.of(Permissions.IAM_ACCOUNT_CREATE, Permissions.IAM_ROLE_MANAGE), null);
                    if (!user.unused() || !accountCreator.createIfAbsent(
                            new AccountCreator.NewAccount(accountId, ActorRealm.STAFF,
                                    AccountRepository.STATUS_ACTIVE, request.displayName(), email, roleCodes),
                            actor.accountId(),
                            AccountAdminService.auditEntry(STAFF_ACCOUNT_CREATE, accountId, actor, reason))) {
                        throw new AccountOperationRejectedException(Code.ACCOUNT_ALREADY_EXISTS);
                    }
                    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
                    syncRequests.request(accountId, KeycloakSyncRequests.Action.SEND_SETUP_EMAIL, now);
                    return repository.findDetail(accountId, now).orElseThrow();
                }));
    }

    private StaffUser findOrCreateDisabled(String email) {
        try {
            return keycloakUsers.findOrCreateDisabled(email);
        } catch (InvalidEmailException ex) {
            throw new InvalidFieldException(
                    "email", InvalidFieldException.Code.INVALID_FORMAT, "email is not a valid address");
        }
    }

    /** Roles are never deleted and their realm and scope never change, so this holds for the later transaction. */
    private List<String> roleCodes(List<UUID> roleIds) {
        List<String> roleCodes = new ArrayList<>();
        for (UUID roleId : roleIds) {
            String field = "roles[" + roleCodes.size() + "].roleId";
            roleCodes.add(roles.findStaffRole(roleId)
                    .orElseThrow(() -> new InvalidFieldException(
                            field, InvalidFieldException.Code.INVALID_VALUE, "roleId is not a role for staff"))
                    .roleCode());
        }
        return roleCodes;
    }
}
