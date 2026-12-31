package io.github.joe830507.mercato.search.api;

/**
 * A search could not be answered completely, so it is not answered at all: showing products as out of stock
 * because stock could not be read would be wrong. Trying again may succeed.
 */
public class SearchUnavailableException extends RuntimeException {

    public SearchUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
