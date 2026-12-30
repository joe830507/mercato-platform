package io.github.joe830507.mercato.iam.internal.account;

import java.util.List;
import java.util.UUID;

/**
 * A staff account to be created. The values are already validated, except that the roles may not exist.
 *
 * @param displayName may be {@code null}
 * @param roleIds     {@code PLATFORM} roles without duplicates
 */
public record NewStaffAccount(String email, String displayName, List<UUID> roleIds) {
}
