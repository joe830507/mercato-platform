package io.github.joe830507.mercato.iam.internal.account;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import java.util.List;
import java.util.UUID;

/**
 * A role with everything it permits, as returned by the admin API.
 *
 * @param system          its permissions cannot be changed through the API
 * @param permissionCodes in alphabetical order
 */
public record Role(
        UUID roleId,
        String roleCode,
        String displayName,
        ActorRealm realmType,
        String scopeType,
        boolean system,
        List<String> permissionCodes,
        long version
) {
}
