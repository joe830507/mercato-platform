package io.github.joe830507.mercato.iam.internal.sync;

/** The two kinds of events Keycloak records. The names are those in {@code keycloak_event_cursors}. */
enum KeycloakEventStream {
    /** What users did themselves, such as signing in. */
    USER,
    /** Changes through the Admin Console or the Admin API. */
    ADMIN
}
