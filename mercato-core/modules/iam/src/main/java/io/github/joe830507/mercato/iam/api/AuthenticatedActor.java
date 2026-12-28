package io.github.joe830507.mercato.iam.api;

import java.util.Objects;
import java.util.Set;

/**
 * Immutable representation of the currently authenticated actor derived from a verified JWT.
 */
public record AuthenticatedActor(
        String subjectId,
        ActorRealm realm,
        Set<MercatoRole> roles,
        String correlationId,
        String traceId
) {

    public AuthenticatedActor {
        if (subjectId == null || subjectId.isBlank()) {
            throw new IllegalArgumentException("subjectId must not be null or blank");
        }
        Objects.requireNonNull(realm, "realm must not be null");
        roles = roles == null ? Set.of() : Set.copyOf(roles);
        if (correlationId == null || correlationId.isBlank()) {
            throw new IllegalArgumentException("correlationId must not be null or blank");
        }
    }

    public boolean isAdmin() {
        return realm == ActorRealm.STAFF && roles.contains(MercatoRole.ADMIN);
    }

    public boolean isOperator() {
        return realm == ActorRealm.STAFF && roles.contains(MercatoRole.OPERATOR);
    }

    public boolean isStaff() {
        return realm == ActorRealm.STAFF && (isAdmin() || isOperator());
    }

    public boolean isBuyer() {
        return realm == ActorRealm.BUYER && roles.contains(MercatoRole.BUYER);
    }

    /**
     * Returns the highest-privilege role name for audit logging.
     */
    public String primaryRole() {
        if (roles.contains(MercatoRole.ADMIN)) {
            return MercatoRole.ADMIN.roleName();
        }
        if (roles.contains(MercatoRole.OPERATOR)) {
            return MercatoRole.OPERATOR.roleName();
        }
        if (roles.contains(MercatoRole.BUYER)) {
            return MercatoRole.BUYER.roleName();
        }
        return "NONE";
    }
}
