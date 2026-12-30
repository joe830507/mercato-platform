package io.github.joe830507.mercato.iam.internal.security;

import java.util.Arrays;

/**
 * Where permissions come from, set by {@code mercato.security.authorization-source}.
 */
public enum AuthorizationSource {

    /** Roles in the access token. The database is not queried. */
    TOKEN("token"),

    /** Decides like {@link #TOKEN}, but also queries the database and reports every difference. */
    SHADOW("shadow"),

    /** Account status and permissions in {@code mercato_iam}. Roles in the token are ignored. */
    DATABASE("database");

    private final String value;

    AuthorizationSource(String value) {
        this.value = value;
    }

    static AuthorizationSource of(String value) {
        return Arrays.stream(values())
                .filter(source -> source.value.equals(value))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "mercato.security.authorization-source must be 'token', 'shadow' or 'database', but was '"
                                + value + "'"
                ));
    }
}
