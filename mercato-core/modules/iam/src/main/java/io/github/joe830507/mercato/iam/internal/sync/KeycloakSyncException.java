package io.github.joe830507.mercato.iam.internal.sync;

/**
 * A Keycloak call failed. The message is stored in {@code last_error}, so it only names the step and the kind of
 * failure, never an address, token, email or response body.
 */
class KeycloakSyncException extends RuntimeException {

    private final boolean needsAttention;

    /**
     * @param needsAttention the settings or data are wrong, so retrying alone will not help
     */
    KeycloakSyncException(String message, boolean needsAttention) {
        super(message);
        this.needsAttention = needsAttention;
    }

    boolean needsAttention() {
        return needsAttention;
    }
}
