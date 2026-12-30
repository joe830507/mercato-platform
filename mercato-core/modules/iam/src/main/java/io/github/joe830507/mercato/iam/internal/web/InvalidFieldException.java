package io.github.joe830507.mercato.iam.internal.web;

/** One field of a request is invalid (HTTP 400). The message must not repeat what the user entered. */
class InvalidFieldException extends IllegalArgumentException {

    enum Code { REQUIRED, TOO_SHORT, TOO_LONG, INVALID_FORMAT, INVALID_VALUE }

    private final String field;
    private final Code code;

    InvalidFieldException(String field, Code code, String message) {
        super(message);
        this.field = field;
        this.code = code;
    }

    String field() {
        return field;
    }

    Code code() {
        return code;
    }
}
