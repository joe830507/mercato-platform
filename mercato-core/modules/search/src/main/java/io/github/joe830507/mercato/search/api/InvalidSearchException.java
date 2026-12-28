package io.github.joe830507.mercato.search.api;

/** The query itself is invalid; the message says why and may be shown to the caller. */
public class InvalidSearchException extends IllegalArgumentException {

    public InvalidSearchException(String message) {
        super(message);
    }
}
