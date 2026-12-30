package io.github.joe830507.mercato.iam.internal.account;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.iam.internal.account.AccountOperationRejectedException.Code;
import io.github.joe830507.mercato.iam.internal.account.NewStaffAccount.InvalidRoleException;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakStaffUsers;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakStaffUsers.StaffUser;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakSyncRequests;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
    private final AdminOperations operations;
    private final KeycloakStaffUsers keycloakUsers;
    private final KeycloakSyncRequests syncRequests;
    private final Clock clock;

    StaffAccountService(
            AccountAdminRepository repository,
            AccountCreator accountCreator,
            AccountLocks locks,
            AdminOperations operations,
            KeycloakStaffUsers keycloakUsers,
            KeycloakSyncRequests syncRequests,
            Clock clock
    ) {
        this.repository = repository;
        this.accountCreator = accountCreator;
        this.locks = locks;
        this.operations = operations;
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
     * @throws InvalidRoleException              if a role cannot be assigned; nothing was changed
     * @throws AccountOperationRejectedException after recording the denial in its own transaction
     * @throws AccountLockTimeoutException       if a lock was not free in time; nothing is audited
     */
    public AccountDetail create(NewStaffAccount request, AuthenticatedActor actor, String reason) {
        List<String> roleCodes = roleCodes(request.roleIds());
        // Keycloak stores emails in lower case.
        String email = request.email().toLowerCase(Locale.ROOT);
        StaffUser user = keycloakUsers.findOrCreateDisabled(email);

        var operation = new AdminOperations.Operation(
                STAFF_ACCOUNT_CREATE,
                Set.of(Permissions.IAM_ACCOUNT_CREATE, Permissions.IAM_ROLE_MANAGE),
                user.accountId(), actor, reason);
        return operations.run(operation, () -> {
            locks.lockForStaffCreation();
            operations.requireStillAuthorized(operation, null);
            if (!user.unused() || !accountCreator.createIfAbsent(
                    new AccountCreator.NewAccount(user.accountId(), ActorRealm.STAFF, AccountRepository.STATUS_ACTIVE,
                            request.displayName(), email, roleCodes),
                    actor.accountId(), operation.auditEntry())) {
                throw new AccountOperationRejectedException(Code.ACCOUNT_ALREADY_EXISTS, null);
            }
            var now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            syncRequests.request(user.accountId(), KeycloakSyncRequests.Action.SEND_SETUP_EMAIL, now);
            return repository.findDetail(user.accountId(), now).orElseThrow();
        });
    }

    /** Roles are never deleted and their realm and scope never change, so this holds for the later transaction. */
    private List<String> roleCodes(List<UUID> roleIds) {
        Map<UUID, String> assignable = repository.findStaffPlatformRoleCodes(roleIds);
        List<String> roleCodes = new ArrayList<>();
        for (int i = 0; i < roleIds.size(); i++) {
            String roleCode = assignable.get(roleIds.get(i));
            if (roleCode == null) {
                throw new InvalidRoleException(i);
            }
            roleCodes.add(roleCode);
        }
        return roleCodes;
    }
}
