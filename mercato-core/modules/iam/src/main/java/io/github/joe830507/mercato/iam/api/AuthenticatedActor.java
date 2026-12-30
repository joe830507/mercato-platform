package io.github.joe830507.mercato.iam.api;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Immutable representation of the currently authenticated actor: the identity comes from a verified JWT,
 * the permissions from the source set in {@code mercato.security.authorization-source}.
 *
 * @param roles             roles claimed by the token; empty when permissions come from the database
 * @param roleCodes         role codes such as {@code SUPER_ADMIN}, for display and audit only
 * @param permissions       {@code PLATFORM}-scoped permission codes only (see {@link Permissions})
 * @param sellerPermissions {@code SELLER}-scoped permission codes by seller id
 * @param displayName       display snapshot, or {@code null}
 */
public record AuthenticatedActor(
        String subjectId,
        ActorRealm realm,
        Set<MercatoRole> roles,
        Set<String> permissions,
        String correlationId,
        String traceId,
        Set<String> roleCodes,
        Map<String, Set<String>> sellerPermissions,
        String displayName
) {

    public AuthenticatedActor {
        if (subjectId == null || subjectId.isBlank()) {
            throw new IllegalArgumentException("subjectId must not be null or blank");
        }
        Objects.requireNonNull(realm, "realm must not be null");
        roles = roles == null ? Set.of() : Set.copyOf(roles);
        permissions = permissions == null ? Set.of() : Set.copyOf(permissions);
        if (correlationId == null || correlationId.isBlank()) {
            throw new IllegalArgumentException("correlationId must not be null or blank");
        }
        roleCodes = roleCodes == null ? Set.of() : Set.copyOf(roleCodes);
        sellerPermissions = sellerPermissions == null ? Map.of() : Map.copyOf(sellerPermissions);
    }

    /**
     * An actor whose permissions come from the roles in the token.
     */
    public AuthenticatedActor(
            String subjectId,
            ActorRealm realm,
            Set<MercatoRole> roles,
            Set<String> permissions,
            String correlationId,
            String traceId
    ) {
        this(subjectId, realm, roles, permissions, correlationId, traceId,
                roles == null ? Set.of() : roles.stream().map(MercatoRole::roleCode).collect(Collectors.toSet()),
                Map.of(), null);
    }

    /**
     * The IAM account id, which is the token subject.
     */
    public String accountId() {
        return subjectId;
    }

    public boolean isAdmin() {
        return realm == ActorRealm.STAFF && roleCodes.contains(MercatoRole.ADMIN.roleCode());
    }

    public boolean isOperator() {
        return realm == ActorRealm.STAFF && roleCodes.contains(MercatoRole.OPERATOR.roleCode());
    }

    public boolean isStaff() {
        return realm == ActorRealm.STAFF && !roleCodes.isEmpty();
    }

    public boolean isBuyer() {
        return realm == ActorRealm.BUYER && roleCodes.contains(MercatoRole.BUYER.roleCode());
    }

    /**
     * Returns the role code to record in the audit log: {@code SUPER_ADMIN} if present, otherwise the first
     * one in alphabetical order.
     */
    public String primaryRole() {
        return primaryRole(roleCodes);
    }

    /** Does the same for role codes that do not belong to the current caller. */
    public static String primaryRole(Set<String> roleCodes) {
        String superAdmin = MercatoRole.ADMIN.roleCode();
        return roleCodes.contains(superAdmin) ? superAdmin : roleCodes.stream().sorted().findFirst().orElse("NONE");
    }
}
