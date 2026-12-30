package io.github.joe830507.mercato.iam.internal.account;

/** One field of a request is invalid (HTTP 400). The message must not repeat what the user entered. */
public class InvalidFieldException extends IllegalArgumentException {

    public enum Code { REQUIRED, TOO_SHORT, TOO_LONG, INVALID_FORMAT, INVALID_VALUE }

    private final String field;
    private final Code code;

    public InvalidFieldException(String field, Code code, String message) {
        super(message);
        this.field = field;
        this.code = code;
    }

    public String field() {
        return field;
    }

    public Code code() {
        return code;
    }
}
