package io.github.joe830507.mercato.cart.internal;

/** A commit failed. The database may have applied it, so the answer must not promise that nothing was written. */
class CommitOutcomeUnknownException extends RuntimeException {

    CommitOutcomeUnknownException(Throwable cause) {
        super("The cart change may or may not have been committed", cause);
    }
}
