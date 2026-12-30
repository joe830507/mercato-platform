package io.github.joe830507.mercato.iam.internal.account;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import java.time.Instant;

/**
 * Filters of the account list. All but {@code realm} may be {@code null}.
 *
 * @param email compared as a whole, ignoring case
 * @param after only accounts listed after this one
 */
public record AccountListQuery(ActorRealm realm, AccountStatus status, String email, Position after) {

    public record Position(Instant createdAt, String accountId) {
    }
}
