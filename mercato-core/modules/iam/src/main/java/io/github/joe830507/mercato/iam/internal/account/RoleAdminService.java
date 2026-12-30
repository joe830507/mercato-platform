package io.github.joe830507.mercato.iam.internal.account;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.iam.internal.account.AccountDetail.RoleAssignment;
import io.github.joe830507.mercato.iam.internal.account.AccountDetail.Warning;
import io.github.joe830507.mercato.iam.internal.account.AccountLocks.LockedAccount;
import io.github.joe830507.mercato.iam.internal.account.AccountLocks.StaffLock;
import io.github.joe830507.mercato.iam.internal.account.AccountOperationRejectedException.Code;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * Creates roles, changes what they permit, and assigns them to staff (sections 5.3 and 7.2 of the IAM design).
 *
 * <p>Every change throws {@link InvalidFieldException} for invalid input, {@link AccountOperationRejectedException}
 * after recording the denial in its own transaction, and {@link AccountLockTimeoutException} if a lock was not free in
 * time. The {@code reason} must already be valid.
 *
 * <p>Some checks run before the locks are taken. They only use what never changes: roles and permissions are never
 * deleted, and neither are their type, {@code is_system} and {@code is_reserved} ever updated.
 */
@Service
public class RoleAdminService {

    public static final String ROLE_CHANGED_METRIC = "mercato_iam_role_changed_total";

    private static final String ROLE_ASSIGN = "ROLE_ASSIGN";
    private static final String ROLE_REVOKE = "ROLE_REVOKE";
    private static final String ROLE_CREATE = "ROLE_CREATE";
    private static final String ROLE_PERMISSIONS_REPLACE = "ROLE_PERMISSIONS_REPLACE";
    private static final String RESOURCE_ACCOUNT = "account";
    private static final String RESOURCE_ROLE = "role";

    /** @param created {@code false} if the account already had the role */
    public record AssignmentResult(RoleAssignment assignment, boolean created) {
    }

    /** @param warnings left out of the JSON when {@code null} */
    public record Revocation(
            UUID assignmentId,
            String accountId,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<Warning> warnings
    ) {
    }

    private final RoleRepository roles;
    private final AccountAdminRepository accountAdmin;
    private final AccountRepository accounts;
    private final AccountLocks locks;
    private final AdminChanges changes;
    private final AuditLogWriter auditLogWriter;
    private final Clock clock;
    private final UuidV7Generator uuidGenerator;
    private final Map<String, Counter> changedCounters;

    RoleAdminService(
            RoleRepository roles,
            AccountAdminRepository accountAdmin,
            AccountRepository accounts,
            AccountLocks locks,
            AdminChanges changes,
            AuditLogWriter auditLogWriter,
            Clock clock,
            MeterRegistry meterRegistry
    ) {
        this.roles = roles;
        this.accountAdmin = accountAdmin;
        this.accounts = accounts;
        this.locks = locks;
        this.changes = changes;
        this.auditLogWriter = auditLogWriter;
        this.clock = clock;
        this.uuidGenerator = new UuidV7Generator(clock);
        this.changedCounters = List.of(ROLE_ASSIGN, ROLE_REVOKE, ROLE_CREATE, ROLE_PERMISSIONS_REPLACE).stream()
                .collect(Collectors.toUnmodifiableMap(Function.identity(), action -> Counter.builder(ROLE_CHANGED_METRIC)
                        .description("Role and role assignment changes made by administrators")
                        .tag("action", action)
                        .register(meterRegistry)));
    }

    /** By role code. {@code afterCode} is {@code null} for the first page. */
    public List<Role> findRoles(String afterCode, int limit) {
        return roles.findRoles(afterCode, limit);
    }

    /** By permission code. {@code afterCode} is {@code null} for the first page. */
    public List<Permission> findPermissions(String afterCode, int limit) {
        return roles.findPermissions(afterCode, limit);
    }

    /** Assigns a role for the whole platform, the only scope staff roles have. A repeated request changes nothing. */
    public AssignmentResult assign(String accountId, UUID roleId, AuthenticatedActor actor, String reason) {
        Role role = roles.findRole(roleId)
                .filter(found -> found.realmType() == ActorRealm.STAFF
                        && found.scopeType().equals(RoleRepository.SCOPE_PLATFORM))
                .orElseThrow(() -> new InvalidFieldException("roleId", InvalidFieldException.Code.INVALID_VALUE,
                        "roleId is not a role for staff"));
        Attempt attempt = new Attempt(ROLE_ASSIGN, RESOURCE_ACCOUNT, accountId, actor, reason,
                Map.of("roleCode", role.roleCode()));

        AssignmentResult result = run(attempt, () -> requireNotOwnAccount(accountId, actor), () -> {
            LockedAccount account = requireStaff(locks.lockForAssignmentChange(roleId, accountId));
            changes.requireStillAuthorized(actor, Permissions.IAM_ROLE_MANAGE, account);
            boolean created = accounts.assignRole(
                    accountId, ActorRealm.STAFF, role.roleCode(), null, actor.accountId());
            RoleAssignment assignment = accountAdmin.findRoleAssignments(accountId).stream()
                    .filter(existing -> existing.roleId().equals(roleId))
                    .findFirst().orElseThrow();
            if (created) {
                auditLogWriter.recordSuccess(attempt.entry()
                        .afterState(state(assignment))
                        .metadata(Map.of("assignmentId", assignment.assignmentId()))
                        .build());
            }
            return new AssignmentResult(assignment, created);
        });
        if (result.created()) {
            changedCounters.get(ROLE_ASSIGN).increment();
        }
        return result;
    }

    public Revocation revoke(String accountId, UUID assignmentId, AuthenticatedActor actor, String reason) {
        Attempt attempt = new Attempt(ROLE_REVOKE, RESOURCE_ACCOUNT, accountId, actor, reason,
                Map.of("assignmentId", assignmentId));

        Revocation revocation = run(attempt, () -> requireNotOwnAccount(accountId, actor), () -> {
            // Which role an assignment is for never changes, so this tells which role to lock.
            StaffLock lock = findAssignment(accountId, assignmentId)
                    .map(found -> locks.lockForAssignmentChange(found.roleId(), accountId))
                    .orElseGet(() -> locks.lockForStaffChange(accountId));
            LockedAccount account = requireStaff(lock);
            // Someone else may have withdrawn it while this request waited.
            RoleAssignment assignment = findAssignment(accountId, assignmentId)
                    .orElseThrow(() -> new AccountOperationRejectedException(Code.NOT_FOUND, account));
            boolean superAdmin = assignment.roleId().equals(lock.superAdminRoleId());
            if (superAdmin && account.status() == AccountStatus.ACTIVE
                    && !accountAdmin.hasOtherActiveHolder(lock.superAdminRoleId(), accountId)) {
                throw new AccountOperationRejectedException(Code.LAST_SUPER_ADMIN, account);
            }
            changes.requireStillAuthorized(actor, Permissions.IAM_ROLE_MANAGE, account);

            roles.deleteAssignment(assignmentId);
            auditLogWriter.recordSuccess(attempt.entry()
                    .beforeState(state(assignment))
                    .metadata(attempt.details())
                    .build());
            return new Revocation(assignmentId, accountId,
                    superAdmin ? List.of(Warning.CHECK_REMAINING_SUPER_ADMIN_LOGIN) : null);
        });
        changedCounters.get(ROLE_REVOKE).increment();
        return revocation;
    }

    /**
     * Creates a role for staff and the whole platform.
     *
     * @param roleCode    already validated
     * @param displayName already validated
     */
    public Role create(
            String roleCode, String displayName, List<String> permissionCodes, AuthenticatedActor actor, String reason) {
        PermissionSet requested = requireKnown(permissionCodes);
        UUID roleId = uuidGenerator.generate();
        // Nothing with this id exists if the request is refused, so the denial names the code instead.
        Attempt attempt = new Attempt(ROLE_CREATE, RESOURCE_ROLE, roleCode, actor, reason,
                Map.of("permissionCodes", requested.codes()));

        Role role = run(attempt, requested::requireNotReserved, () -> {
            locks.lockForRoleCreation();
            if (roles.codeExists(roleCode)) {
                throw new AccountOperationRejectedException(Code.ROLE_CODE_EXISTS);
            }
            changes.requireStillAuthorized(actor, Permissions.IAM_ROLE_MANAGE, null);

            Instant now = clock.instant();
            roles.createStaffRole(roleId, roleCode, displayName, now);
            roles.replacePermissions(roleId, requested.codes(), now);
            Role created = roles.findRole(roleId).orElseThrow();
            auditLogWriter.recordSuccess(attempt.entry()
                    .resourceId(roleId.toString())
                    .afterState(state(created))
                    .build());
            return created;
        });
        changedCounters.get(ROLE_CREATE).increment();
        return role;
    }

    /** Replaces everything the role permits. If several rules are broken, the first one in the order below decides. */
    public Role replacePermissions(
            UUID roleId, List<String> permissionCodes, long expectedVersion, AuthenticatedActor actor, String reason) {
        PermissionSet requested = requireKnown(permissionCodes);
        Attempt attempt = new Attempt(ROLE_PERMISSIONS_REPLACE, RESOURCE_ROLE, roleId.toString(), actor, reason,
                Map.of("permissionCodes", requested.codes(), "expectedVersion", expectedVersion));

        Role role = run(attempt, () -> {
            Role found = roles.findRole(roleId)
                    .orElseThrow(() -> new AccountOperationRejectedException(Code.NOT_FOUND));
            requireNotOwnRole(roleId, actor);
            if (found.system()) {
                throw new AccountOperationRejectedException(Code.SYSTEM_ROLE_IMMUTABLE);
            }
            requested.requireNotReserved();
        }, () -> {
            locks.lockForRoleChange(roleId);
            // Someone else may have given the administrator this role while this request waited.
            requireNotOwnRole(roleId, actor);
            Role before = roles.findRole(roleId).orElseThrow();
            if (before.version() != expectedVersion) {
                throw new AccountOperationRejectedException(Code.VERSION_CONFLICT);
            }
            changes.requireStillAuthorized(actor, Permissions.IAM_ROLE_MANAGE, null);

            Instant now = clock.instant();
            roles.replacePermissions(roleId, requested.codes(), now);
            roles.incrementVersion(roleId, now);
            Role after = roles.findRole(roleId).orElseThrow();
            auditLogWriter.recordSuccess(attempt.entry().beforeState(state(before)).afterState(state(after)).build());
            return after;
        });
        changedCounters.get(ROLE_PERMISSIONS_REPLACE).increment();
        return role;
    }

    /** @param details what was asked for, recorded if the request is refused */
    private record Attempt(
            String action,
            String resourceType,
            String resourceId,
            AuthenticatedActor actor,
            String reason,
            Map<String, Object> details
    ) {

        AuditLogEntry.Builder entry() {
            return AuditLogEntry.builder()
                    .actor(actor)
                    .action(action)
                    .resourceType(resourceType)
                    .resourceId(resourceId.isBlank() ? "unknown" : resourceId)
                    .reason(reason);
        }

        AuditLogEntry denied(AccountOperationRejectedException rejection) {
            Map<String, Object> metadata = new LinkedHashMap<>(details);
            metadata.put("errorCode", rejection.code().name());
            return entry().metadata(metadata).build();
        }
    }

    /** Runs the checks that need no lock, then the change in a transaction. */
    private <T> T run(Attempt attempt, Runnable checks, Supplier<T> change) {
        return changes.auditingRejections(attempt::denied, () -> {
            checks.run();
            return changes.inTransaction(
                    attempt.action(), attempt.resourceId(), attempt.actor().correlationId(), change);
        });
    }

    private static void requireNotOwnAccount(String accountId, AuthenticatedActor actor) {
        if (accountId.equals(actor.accountId())) {
            throw new AccountOperationRejectedException(Code.SELF_ROLE_CHANGE_FORBIDDEN);
        }
    }

    private void requireNotOwnRole(UUID roleId, AuthenticatedActor actor) {
        if (roles.isHeldBy(roleId, actor.accountId())) {
            throw new AccountOperationRejectedException(Code.SELF_ROLE_CHANGE_FORBIDDEN);
        }
    }

    private static LockedAccount requireStaff(StaffLock lock) {
        LockedAccount account = lock.account()
                .orElseThrow(() -> new AccountOperationRejectedException(Code.NOT_FOUND));
        if (account.realm() != ActorRealm.STAFF) {
            throw new AccountOperationRejectedException(Code.INVALID_STATUS_TRANSITION, account);
        }
        return account;
    }

    private Optional<RoleAssignment> findAssignment(String accountId, UUID assignmentId) {
        return accountAdmin.findRoleAssignments(accountId).stream()
                .filter(assignment -> assignment.assignmentId().equals(assignmentId))
                .findFirst();
    }

    private record PermissionSet(Set<String> codes, boolean reserved) {

        void requireNotReserved() {
            if (reserved) {
                throw new AccountOperationRejectedException(Code.RESERVED_PERMISSION);
            }
        }
    }

    private PermissionSet requireKnown(List<String> permissionCodes) {
        // Compared in Java, so that no text from the request reaches the database before it is known to be valid.
        Map<String, Boolean> reservedByCode = roles.findPermissions(null, Integer.MAX_VALUE).stream()
                .collect(Collectors.toMap(Permission::permissionCode, Permission::reserved));
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < permissionCodes.size(); i++) {
            String code = permissionCodes.get(i);
            if (!reservedByCode.containsKey(code) || !seen.add(code)) {
                throw new InvalidFieldException("permissionCodes[" + i + "]", InvalidFieldException.Code.INVALID_VALUE,
                        "permissionCodes must contain existing permissions, each only once");
            }
        }
        return new PermissionSet(new TreeSet<>(seen), seen.stream().anyMatch(reservedByCode::get));
    }

    private static Map<String, Object> state(RoleAssignment assignment) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("roleCode", assignment.roleCode());
        state.put("scopeType", assignment.scopeType());
        state.put("scopeId", assignment.scopeId());
        return state;
    }

    private static Map<String, Object> state(Role role) {
        return Map.of("roleCode", role.roleCode(), "permissionCodes", role.permissionCodes(), "version", role.version());
    }
}
