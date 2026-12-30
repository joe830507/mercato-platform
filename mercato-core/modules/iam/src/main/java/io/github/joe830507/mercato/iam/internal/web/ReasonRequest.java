package io.github.joe830507.mercato.iam.internal.web;

import io.github.joe830507.mercato.iam.internal.account.InvalidFieldException;

/** Body of admin operations that only need a reason. */
record ReasonRequest(String reason) {

    private static final int MIN_LENGTH = 5;
    private static final int MAX_LENGTH = 500;

    /** The reason without surrounding whitespace. Its length is counted in Unicode code points. */
    String validReason() {
        if (reason == null || reason.isBlank()) {
            throw new InvalidFieldException("reason", InvalidFieldException.Code.REQUIRED, "reason is required");
        }
        String stripped = reason.strip();
        // The audit log would drop these, which could leave less than the minimum length.
        if (stripped.chars().anyMatch(c -> Character.isISOControl(c) && !Character.isWhitespace(c))) {
            throw new InvalidFieldException("reason", InvalidFieldException.Code.INVALID_FORMAT,
                    "reason must not contain control characters");
        }
        int length = stripped.codePointCount(0, stripped.length());
        if (length < MIN_LENGTH) {
            throw new InvalidFieldException("reason", InvalidFieldException.Code.TOO_SHORT,
                    "reason must have at least " + MIN_LENGTH + " characters");
        }
        if (length > MAX_LENGTH) {
            throw new InvalidFieldException("reason", InvalidFieldException.Code.TOO_LONG,
                    "reason must not exceed " + MAX_LENGTH + " characters");
        }
        return stripped;
    }
}
