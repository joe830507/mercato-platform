package io.github.joe830507.mercato.iam.internal.account;

/** Other changes held a needed row lock for too long. Everything was rolled back, so the request can be repeated. */
public class AccountLockTimeoutException extends RuntimeException {

    AccountLockTimeoutException(Throwable cause) {
        super("Timed out waiting for another change to finish", cause);
    }
}
