package io.github.joe830507.mercato.iam.internal.web;

import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import java.util.List;

/**
 * The {@code Me} schema of {@code docs/api/iam-openapi.yaml}. Lists are sorted so that responses are stable.
 */
public record MeResponse(
        String accountId,
        String displayName,
        String realm,
        List<String> roles,
        List<String> permissions
) {

    static MeResponse of(AuthenticatedActor actor) {
        return new MeResponse(
                actor.accountId(),
                actor.displayName(),
                actor.realm().realmName(),
                actor.roleCodes().stream().sorted().toList(),
                actor.permissions().stream().sorted().toList()
        );
    }
}
