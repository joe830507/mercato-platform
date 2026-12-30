package io.github.joe830507.mercato.iam.internal.account;

import org.springframework.http.HttpStatus;

/** An administrator's change was refused by a business rule. Nothing was changed. */
public class AccountOperationRejectedException extends RuntimeException {

    public enum Code {
        NOT_FOUND(HttpStatus.NOT_FOUND, "Not Found", "Account not found"),
        INVALID_STATUS_TRANSITION(HttpStatus.CONFLICT, "Invalid Status Transition",
                "The type or status of the account does not allow this operation"),
        ACCOUNT_ALREADY_EXISTS(HttpStatus.CONFLICT, "Account Already Exists",
                "A staff account with this email already exists"),
        LAST_SUPER_ADMIN(HttpStatus.CONFLICT, "Last Super Admin",
                "At least one active SUPER_ADMIN must remain"),
        ACCOUNT_NOT_ACTIVE(HttpStatus.FORBIDDEN, "Account Not Active", "The account is not active"),
        FORBIDDEN(HttpStatus.FORBIDDEN, "Forbidden", "Access denied");

        private final HttpStatus status;
        private final String title;
        private final String detail;

        Code(HttpStatus status, String title, String detail) {
            this.status = status;
            this.title = title;
            this.detail = detail;
        }

        public HttpStatus status() {
            return status;
        }

        public String title() {
            return title;
        }

        public String detail() {
            return detail;
        }
    }

    private final Code code;
    private final transient AccountLocks.LockedAccount account;

    /** @param account the target as it was, or {@code null} if it does not exist or was not read */
    AccountOperationRejectedException(Code code, AccountLocks.LockedAccount account) {
        super(code.detail());
        this.code = code;
        this.account = account;
    }

    public Code code() {
        return code;
    }

    AccountLocks.LockedAccount account() {
        return account;
    }
}
