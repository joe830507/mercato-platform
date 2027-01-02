package io.github.joe830507.mercato.iam.internal.security;

import static io.github.joe830507.mercato.iam.api.Permissions.*;

import io.github.joe830507.mercato.iam.api.MercatoRole;
import java.util.Collection;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Permissions granted by the roles in a token while {@code mercato.security.authorization-source} is
 * {@code token} or {@code shadow}: {@code ADMIN}, {@code OPERATOR} and {@code BUYER} stand for {@code SUPER_ADMIN},
 * {@code OPS_ADMIN} and {@code BUYER} in section 7.1 of the IAM design.
 */
final class TokenRolePermissions {

    private static final Set<String> BUYER = Set.of(
            IAM_SELF_READ, IAM_SELF_REVOKE_SESSIONS,
            CART_OWN_MANAGE, CHECKOUT_OWN_CREATE, ORDER_OWN_READ, ORDER_OWN_CANCEL, ORDER_OWN_CONFIRM_RECEIPT,
            PAYMENT_OWN_CREATE, PAYMENT_OWN_READ
    );

    private static final Set<String> OPS_ADMIN = Set.of(
            IAM_SELF_READ, IAM_SELF_REVOKE_SESSIONS,
            OUTBOX_EVENT_READ,
            CATALOG_PRODUCT_READ, CATALOG_PRODUCT_WRITE, CATALOG_PRODUCT_PUBLISH, CATALOG_CATEGORY_WRITE,
            INVENTORY_STOCK_READ, INVENTORY_STOCK_ADJUST,
            ORDER_READ, ORDER_SHIP, ORDER_CANCEL,
            PAYMENT_REFUND_READ, PAYMENT_REFUND_RETRY,
            PAYMENT_RECONCILIATION_READ, PAYMENT_RECONCILIATION_RUN, PAYMENT_RECONCILIATION_RESOLVE
    );

    private static final Set<String> SUPER_ADMIN = Stream.concat(OPS_ADMIN.stream(), Stream.of(
            IAM_ACCOUNT_READ, IAM_ACCOUNT_CREATE, IAM_ACCOUNT_DISABLE, IAM_ACCOUNT_SUSPEND, IAM_ACCOUNT_UNLOCK,
            IAM_ROLE_READ, IAM_ROLE_MANAGE,
            AUDIT_LOG_READ,
            OUTBOX_EVENT_REPLAY,
            PAYMENT_REFUND_MANUAL_SETTLE
    )).collect(Collectors.toUnmodifiableSet());

    private TokenRolePermissions() {
    }

    static Set<String> of(Collection<MercatoRole> roles) {
        return roles.stream()
                .flatMap(role -> of(role).stream())
                .collect(Collectors.toUnmodifiableSet());
    }

    private static Set<String> of(MercatoRole role) {
        return switch (role) {
            case BUYER -> BUYER;
            case OPERATOR -> OPS_ADMIN;
            case ADMIN -> SUPER_ADMIN;
        };
    }
}
