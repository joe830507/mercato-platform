package io.github.joe830507.mercato.iam.api;

/**
 * Permission codes from section 7.1 of the IAM design, for use with {@code hasAuthority} and
 * {@link ActorContext#requirePermission(String)}.
 */
public final class Permissions {

    public static final String IAM_ACCOUNT_READ = "iam:account:read";
    public static final String IAM_ACCOUNT_CREATE = "iam:account:create";
    public static final String IAM_ACCOUNT_DISABLE = "iam:account:disable";
    public static final String IAM_ACCOUNT_SUSPEND = "iam:account:suspend";
    public static final String IAM_ACCOUNT_UNLOCK = "iam:account:unlock";
    public static final String IAM_ROLE_READ = "iam:role:read";
    public static final String IAM_ROLE_MANAGE = "iam:role:manage";
    public static final String IAM_SELF_READ = "iam:self:read";
    public static final String IAM_SELF_REVOKE_SESSIONS = "iam:self:revoke_sessions";
    public static final String AUDIT_LOG_READ = "audit:log:read";
    public static final String OUTBOX_EVENT_READ = "outbox:event:read";
    public static final String OUTBOX_EVENT_REPLAY = "outbox:event:replay";
    public static final String CATALOG_PRODUCT_READ = "catalog:product:read";
    public static final String CATALOG_PRODUCT_WRITE = "catalog:product:write";
    public static final String CATALOG_PRODUCT_PUBLISH = "catalog:product:publish";
    public static final String CATALOG_CATEGORY_WRITE = "catalog:category:write";
    public static final String INVENTORY_STOCK_READ = "inventory:stock:read";
    public static final String INVENTORY_STOCK_ADJUST = "inventory:stock:adjust";
    public static final String ORDER_READ = "order:read";
    public static final String ORDER_SHIP = "order:ship";
    public static final String ORDER_CANCEL = "order:cancel";
    public static final String CART_OWN_MANAGE = "cart:own:manage";
    public static final String CHECKOUT_OWN_CREATE = "checkout:own:create";
    public static final String ORDER_OWN_READ = "order:own:read";
    public static final String ORDER_OWN_CANCEL = "order:own:cancel";
    public static final String ORDER_OWN_CONFIRM_RECEIPT = "order:own:confirm_receipt";

    public static final String PAYMENT_OWN_CREATE = "payment:own:create";
    public static final String PAYMENT_OWN_READ = "payment:own:read";
    public static final String PAYMENT_REFUND_READ = "payment:refund:read";
    public static final String PAYMENT_REFUND_RETRY = "payment:refund:retry";
    public static final String PAYMENT_RECONCILIATION_READ = "payment:reconciliation:read";
    public static final String PAYMENT_RECONCILIATION_RUN = "payment:reconciliation:run";
    public static final String PAYMENT_RECONCILIATION_RESOLVE = "payment:reconciliation:resolve";
    public static final String PAYMENT_REFUND_MANUAL_SETTLE = "payment:refund:manual_settle";

    private Permissions() {
    }
}
