package io.github.joe830507.mercato.iam.internal.sync;

/** Keycloak does not accept the email of a new user. */
public class InvalidEmailException extends RuntimeException {

    InvalidEmailException() {
        super("Keycloak does not accept this email");
    }
}
