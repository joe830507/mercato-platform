package io.github.joe830507.mercato.iam.internal.account;

import java.util.Map;
import java.util.Set;

/**
 * What one account may do, as read by a single query.
 *
 * @param permissions       {@code PLATFORM}-scoped permission codes
 * @param sellerPermissions {@code SELLER}-scoped permission codes by seller id
 */
public record AccountAuthorization(
        String status,
        String displayName,
        Set<String> roleCodes,
        Set<String> permissions,
        Map<String, Set<String>> sellerPermissions
) {

    public boolean isActive() {
        return AccountRepository.STATUS_ACTIVE.equals(status);
    }
}
