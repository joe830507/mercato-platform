package io.github.joe830507.mercato.iam.internal.account;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import java.time.Instant;

/**
 * One row of the account list.
 *
 * @param email display snapshot that may be outdated, or {@code null}
 */
public record AccountSummary(
        String accountId,
        ActorRealm realmType,
        AccountStatus status,
        String displayName,
        String email,
        Instant createdAt,
        Instant updatedAt
) {
}
