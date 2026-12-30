package io.github.joe830507.mercato.iam.internal.security;

import org.springframework.security.access.AccessDeniedException;

/**
 * The caller is authenticated but the account is suspended, disabled or deactivated (HTTP 403
 * {@code ACCOUNT_NOT_ACTIVE}). Not an authentication exception, which would become a 401.
 */
class AccountNotActiveException extends AccessDeniedException {

    AccountNotActiveException() {
        super("Account is not active");
    }
}
