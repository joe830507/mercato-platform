package io.github.joe830507.mercato.iam.internal.account;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.joe830507.mercato.iam.api.ActorRealm;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One account with its roles, as returned by the admin API.
 *
 * @param warnings left out of the JSON when {@code null}
 */
public record AccountDetail(
        String accountId,
        ActorRealm realmType,
        AccountStatus status,
        String displayName,
        String email,
        Instant createdAt,
        Instant updatedAt,
        List<RoleAssignment> roleAssignments,
        long version,
        KeycloakSync keycloakSync,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<Warning> warnings
) {

    public enum KeycloakSync {
        PENDING,
        /** Has been waiting for more than two minutes and is still being retried. */
        DELAYED,
        SYNCED
    }

    public enum Warning { CHECK_REMAINING_SUPER_ADMIN_LOGIN }

    public record RoleAssignment(
            UUID assignmentId,
            UUID roleId,
            String roleCode,
            String scopeType,
            String scopeId,
            Instant createdAt
    ) {
    }

    AccountDetail withWarning(Warning warning) {
        return new AccountDetail(accountId, realmType, status, displayName, email, createdAt, updatedAt,
                roleAssignments, version, keycloakSync, List.of(warning));
    }
}
