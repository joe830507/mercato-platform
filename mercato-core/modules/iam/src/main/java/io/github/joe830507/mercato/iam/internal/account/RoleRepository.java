package io.github.joe830507.mercato.iam.internal.account;

import static io.github.joe830507.mercato.iam.internal.jooq.Tables.ACCOUNT_ROLES;
import static io.github.joe830507.mercato.iam.internal.jooq.Tables.PERMISSIONS;
import static io.github.joe830507.mercato.iam.internal.jooq.Tables.ROLES;
import static io.github.joe830507.mercato.iam.internal.jooq.Tables.ROLE_PERMISSIONS;
import static org.jooq.impl.DSL.arrayAgg;
import static org.jooq.impl.DSL.field;
import static org.jooq.impl.DSL.noCondition;
import static org.jooq.impl.DSL.select;
import static org.jooq.impl.DSL.val;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.springframework.stereotype.Repository;

/** Reads and writes {@code roles} and {@code role_permissions}. */
@Repository
class RoleRepository {

    static final String SCOPE_PLATFORM = "PLATFORM";

    private final DSLContext dsl;

    RoleRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    /** @param afterCode {@code null} for the first page */
    List<Role> findRoles(String afterCode, int limit) {
        return find(afterCode == null ? noCondition() : ROLES.ROLE_CODE.gt(afterCode), limit);
    }

    Optional<Role> findRole(UUID roleId) {
        return find(ROLES.ROLE_ID.eq(roleId), 1).stream().findFirst();
    }

    /** Empty unless staff can hold the role for the whole platform. */
    Optional<Role> findStaffRole(UUID roleId) {
        return findRole(roleId).filter(role ->
                role.realmType() == ActorRealm.STAFF && role.scopeType().equals(SCOPE_PLATFORM));
    }

    /** One statement, so that the permissions always belong to the version next to them. */
    private List<Role> find(Condition condition, int limit) {
        Field<String[]> permissionCodes = field(select(arrayAgg(ROLE_PERMISSIONS.PERMISSION_CODE))
                .from(ROLE_PERMISSIONS)
                .where(ROLE_PERMISSIONS.ROLE_ID.eq(ROLES.ROLE_ID)));
        return dsl.select(ROLES.ROLE_ID, ROLES.ROLE_CODE, ROLES.DISPLAY_NAME, ROLES.REALM_TYPE, ROLES.SCOPE_TYPE,
                        ROLES.IS_SYSTEM, permissionCodes, ROLES.VERSION)
                .from(ROLES)
                .where(condition)
                .orderBy(ROLES.ROLE_CODE)
                .limit(limit)
                .fetch(row -> new Role(row.value1(), row.value2(), row.value3(), row.value4(), row.value5(),
                        row.value6(),
                        // NULL if the role has none.
                        row.value7() == null ? List.of() : Stream.of(row.value7()).sorted().toList(),
                        row.value8()));
    }

    /** @param afterCode {@code null} for the first page */
    List<Permission> findPermissions(String afterCode, int limit) {
        return dsl.select(PERMISSIONS.PERMISSION_CODE, PERMISSIONS.DESCRIPTION, PERMISSIONS.IS_RESERVED)
                .from(PERMISSIONS)
                .where(afterCode == null ? noCondition() : PERMISSIONS.PERMISSION_CODE.gt(afterCode))
                .orderBy(PERMISSIONS.PERMISSION_CODE)
                .limit(limit)
                .fetch(row -> new Permission(row.value1(), row.value2(), row.value3()));
    }

    /** Whether any account holds the role, whatever its status. */
    boolean isHeld(String roleCode) {
        return dsl.fetchExists(dsl.selectOne()
                .from(ACCOUNT_ROLES)
                .join(ROLES).on(ROLES.ROLE_ID.eq(ACCOUNT_ROLES.ROLE_ID))
                .where(ROLES.ROLE_CODE.eq(roleCode)));
    }

    boolean isHeldBy(UUID roleId, String accountId) {
        return dsl.fetchExists(ACCOUNT_ROLES,
                ACCOUNT_ROLES.ROLE_ID.eq(roleId).and(ACCOUNT_ROLES.ACCOUNT_ID.eq(accountId)));
    }

    /**
     * Only reliable while {@link AccountLocks} holds the {@code SUPER_ADMIN} role. {@code ON CONFLICT} would not do:
     * PostgreSQL checks {@code chk_roles_allows_reserved} first, which fails for the code {@code SUPER_ADMIN}.
     */
    boolean codeExists(String roleCode) {
        return dsl.fetchExists(ROLES, ROLES.ROLE_CODE.eq(roleCode));
    }

    /** Creates a {@code STAFF} role for the whole platform. */
    void createStaffRole(UUID roleId, String roleCode, String displayName, Instant now) {
        dsl.insertInto(ROLES)
                .set(ROLES.ROLE_ID, roleId)
                .set(ROLES.ROLE_CODE, roleCode)
                .set(ROLES.REALM_TYPE, ActorRealm.STAFF)
                .set(ROLES.SCOPE_TYPE, SCOPE_PLATFORM)
                .set(ROLES.DISPLAY_NAME, displayName)
                .set(ROLES.IS_SYSTEM, false)
                .set(ROLES.ALLOWS_RESERVED, false)
                .set(ROLES.VERSION, 1L)
                .set(ROLES.CREATED_AT, now)
                .set(ROLES.UPDATED_AT, now)
                .execute();
    }

    /** The role must be locked. */
    void incrementVersion(UUID roleId, Instant now) {
        dsl.update(ROLES)
                .set(ROLES.VERSION, ROLES.VERSION.plus(1))
                .set(ROLES.UPDATED_AT, now)
                .where(ROLES.ROLE_ID.eq(roleId))
                .execute();
    }

    /**
     * Permissions the role keeps are not touched. The flags are copied from both tables, so that the constraints of
     * {@code role_permissions} refuse a reserved permission even if the caller did not check.
     */
    void replacePermissions(UUID roleId, Collection<String> permissionCodes, Instant now) {
        dsl.deleteFrom(ROLE_PERMISSIONS)
                .where(ROLE_PERMISSIONS.ROLE_ID.eq(roleId),
                        ROLE_PERMISSIONS.PERMISSION_CODE.notIn(permissionCodes))
                .execute();
        dsl.insertInto(ROLE_PERMISSIONS,
                        ROLE_PERMISSIONS.ROLE_ID, ROLE_PERMISSIONS.PERMISSION_CODE, ROLE_PERMISSIONS.ALLOWS_RESERVED,
                        ROLE_PERMISSIONS.IS_RESERVED, ROLE_PERMISSIONS.CREATED_AT)
                .select(select(ROLES.ROLE_ID, PERMISSIONS.PERMISSION_CODE, ROLES.ALLOWS_RESERVED,
                        PERMISSIONS.IS_RESERVED, val(now, ROLE_PERMISSIONS.CREATED_AT))
                        .from(ROLES).crossJoin(PERMISSIONS)
                        .where(ROLES.ROLE_ID.eq(roleId), PERMISSIONS.PERMISSION_CODE.in(permissionCodes)))
                .onConflictDoNothing()
                .execute();
    }

    void deleteAssignment(UUID assignmentId) {
        dsl.deleteFrom(ACCOUNT_ROLES).where(ACCOUNT_ROLES.ASSIGNMENT_ID.eq(assignmentId)).execute();
    }
}
