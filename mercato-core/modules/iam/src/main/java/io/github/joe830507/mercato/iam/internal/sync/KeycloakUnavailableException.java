package io.github.joe830507.mercato.iam.internal.sync;

/** Keycloak did not do what the caller has to wait for. Trying again is safe. */
public class KeycloakUnavailableException extends RuntimeException {

    KeycloakUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
