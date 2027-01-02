-- Timestamps have no DEFAULT on purpose: the application always supplies them from its Clock.
-- Recipient data lives only in order_recipients.

-- One row per (buyer, Idempotency-Key). Decides who may work on the checkout and keeps the final answer.
CREATE TABLE mercato_ordering.checkout_requests (
    request_id      VARCHAR(64)  NOT NULL,
    buyer_id        VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(64)  NOT NULL,
    content_hash    VARCHAR(64)  NOT NULL,
    status          VARCHAR(16)  NOT NULL,
    lease_token     UUID,
    lease_until     TIMESTAMPTZ,
    checkout_id     VARCHAR(64),
    result_status   SMALLINT,
    result_code     VARCHAR(64),
    result_body     JSONB,
    created_at      TIMESTAMPTZ  NOT NULL,
    updated_at      TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_checkout_requests PRIMARY KEY (request_id),
    CONSTRAINT uq_checkout_requests_key UNIQUE (buyer_id, idempotency_key),
    CONSTRAINT chk_checkout_requests_hash CHECK (content_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_checkout_requests_lease CHECK ((lease_token IS NULL) = (lease_until IS NULL)),
    CONSTRAINT chk_checkout_requests_result CHECK (
        (status = 'PROCESSING' AND result_status IS NULL AND result_code IS NULL AND result_body IS NULL)
        OR (status = 'COMPLETED' AND lease_token IS NULL
            AND result_status IS NOT NULL AND result_body IS NOT NULL
            AND ((result_status = 201 AND result_code IS NULL AND checkout_id IS NOT NULL)
                OR (result_status = 409 AND result_code IS NOT NULL
                    AND result_code IN ('ITEM_UNAVAILABLE', 'PRICE_CHANGED', 'OUT_OF_STOCK'))))
    )
);

-- One row per checkout_id. A request gets a new session after its previous one was voided.
CREATE TABLE mercato_ordering.checkout_sessions (
    checkout_id           VARCHAR(64) NOT NULL,
    request_id            VARCHAR(64) NOT NULL,
    status                VARCHAR(16) NOT NULL,
    items                 JSONB       NOT NULL,
    currency              VARCHAR(3)  NOT NULL,
    subtotal_minor        BIGINT      NOT NULL,
    shipping_fee_minor    BIGINT      NOT NULL,
    discount_amount_minor BIGINT      NOT NULL,
    total_amount_minor    BIGINT      NOT NULL,
    payment_deadline_at   TIMESTAMPTZ NOT NULL,
    settled_payment_id    VARCHAR(64),
    created_at            TIMESTAMPTZ NOT NULL,
    updated_at            TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_checkout_sessions PRIMARY KEY (checkout_id),
    CONSTRAINT fk_checkout_sessions_request
        FOREIGN KEY (request_id) REFERENCES mercato_ordering.checkout_requests (request_id),
    CONSTRAINT chk_checkout_sessions_status CHECK (status IN ('OPEN', 'ORDERED', 'VOIDED')),
    CONSTRAINT chk_checkout_sessions_items
        CHECK (jsonb_typeof(items) = 'array' AND jsonb_array_length(items) > 0),
    CONSTRAINT chk_checkout_sessions_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_checkout_sessions_amounts CHECK (
        subtotal_minor > 0 AND shipping_fee_minor >= 0 AND discount_amount_minor >= 0
        AND total_amount_minor > 0
        AND total_amount_minor = subtotal_minor + shipping_fee_minor - discount_amount_minor),
    CONSTRAINT chk_checkout_sessions_deadline CHECK (payment_deadline_at > created_at),
    CONSTRAINT chk_checkout_sessions_settled CHECK (settled_payment_id IS NULL OR status = 'ORDERED')
);

-- A request never has two live sessions, so one key can never produce two orders.
CREATE UNIQUE INDEX uq_checkout_sessions_live
    ON mercato_ordering.checkout_sessions (request_id)
    WHERE status IN ('OPEN', 'ORDERED');

CREATE TABLE mercato_ordering.orders (
    order_id              VARCHAR(64)  NOT NULL,
    order_no              VARCHAR(19)  NOT NULL,
    checkout_id           VARCHAR(64)  NOT NULL,
    buyer_id              VARCHAR(128) NOT NULL,
    seller_id             VARCHAR(64)  NOT NULL,
    status                VARCHAR(24)  NOT NULL,
    version               BIGINT       NOT NULL,
    currency              VARCHAR(3)   NOT NULL,
    subtotal_minor        BIGINT       NOT NULL,
    shipping_fee_minor    BIGINT       NOT NULL,
    discount_amount_minor BIGINT       NOT NULL,
    total_amount_minor    BIGINT       NOT NULL,
    payment_deadline_at   TIMESTAMPTZ  NOT NULL,
    carrier               VARCHAR(50),
    tracking_number       VARCHAR(50),
    paid_at               TIMESTAMPTZ,
    shipped_at            TIMESTAMPTZ,
    delivered_at          TIMESTAMPTZ,
    completed_at          TIMESTAMPTZ,
    created_at            TIMESTAMPTZ  NOT NULL,
    updated_at            TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_orders PRIMARY KEY (order_id),
    CONSTRAINT uq_orders_order_no UNIQUE (order_no),
    -- One order per seller in a checkout; P0 has a single seller.
    CONSTRAINT uq_orders_checkout_seller UNIQUE (checkout_id, seller_id),
    CONSTRAINT fk_orders_checkout
        FOREIGN KEY (checkout_id) REFERENCES mercato_ordering.checkout_sessions (checkout_id),
    CONSTRAINT chk_orders_order_no CHECK (order_no ~ '^ORD-[0-9]{8}-[2-9A-HJKMNP-TV-Z]{6}$'),
    CONSTRAINT chk_orders_status CHECK (status IN (
        'PENDING_PAYMENT', 'PAID', 'PREPARING', 'SHIPPED', 'DELIVERED', 'COMPLETED',
        'CANCELLING', 'CANCELLED', 'EXPIRED')),
    CONSTRAINT chk_orders_version CHECK (version >= 1),
    CONSTRAINT chk_orders_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_orders_amounts CHECK (
        subtotal_minor > 0 AND shipping_fee_minor >= 0 AND discount_amount_minor >= 0
        AND total_amount_minor > 0
        AND total_amount_minor = subtotal_minor + shipping_fee_minor - discount_amount_minor),
    CONSTRAINT chk_orders_twd_whole_dollar CHECK (currency <> 'TWD' OR total_amount_minor % 100 = 0),
    CONSTRAINT chk_orders_paid CHECK (
        (status NOT IN ('PENDING_PAYMENT', 'EXPIRED') OR paid_at IS NULL)
        AND (status NOT IN ('PAID', 'PREPARING', 'SHIPPED', 'DELIVERED', 'COMPLETED', 'CANCELLING')
            OR paid_at IS NOT NULL)),
    CONSTRAINT chk_orders_shipped CHECK (
        (status IN ('SHIPPED', 'DELIVERED', 'COMPLETED')) = (shipped_at IS NOT NULL)
        AND (shipped_at IS NULL) = (carrier IS NULL)
        AND (shipped_at IS NULL) = (tracking_number IS NULL)),
    CONSTRAINT chk_orders_delivered CHECK ((status IN ('DELIVERED', 'COMPLETED')) = (delivered_at IS NOT NULL)),
    CONSTRAINT chk_orders_completed CHECK ((status = 'COMPLETED') = (completed_at IS NOT NULL))
);

CREATE INDEX idx_orders_buyer ON mercato_ordering.orders (buyer_id, created_at DESC, order_id DESC);
CREATE INDEX idx_orders_created ON mercato_ordering.orders (created_at DESC, order_id DESC);
CREATE INDEX idx_orders_status_created
    ON mercato_ordering.orders (status, created_at DESC, order_id DESC);
CREATE INDEX idx_orders_payment_due
    ON mercato_ordering.orders (payment_deadline_at, order_id) WHERE status = 'PENDING_PAYMENT';
CREATE INDEX idx_orders_auto_complete
    ON mercato_ordering.orders (delivered_at, order_id) WHERE status = 'DELIVERED';

CREATE TABLE mercato_ordering.order_items (
    order_id         VARCHAR(64)  NOT NULL,
    sku_id           VARCHAR(64)  NOT NULL,
    line_no          SMALLINT     NOT NULL,
    product_id       VARCHAR(64)  NOT NULL,
    product_title    VARCHAR(200) NOT NULL,
    spec_name        VARCHAR(512) NOT NULL,
    attributes       JSONB        NOT NULL,
    unit_price_minor BIGINT       NOT NULL,
    quantity         INTEGER      NOT NULL,
    subtotal_minor   BIGINT       NOT NULL,

    CONSTRAINT pk_order_items PRIMARY KEY (order_id, sku_id),
    CONSTRAINT uq_order_items_line UNIQUE (order_id, line_no),
    CONSTRAINT fk_order_items_order
        FOREIGN KEY (order_id) REFERENCES mercato_ordering.orders (order_id),
    CONSTRAINT chk_order_items_amounts CHECK (
        line_no >= 1 AND unit_price_minor > 0 AND quantity > 0
        AND subtotal_minor = unit_price_minor * quantity)
);

CREATE TABLE mercato_ordering.order_recipients (
    order_id       VARCHAR(64)  NOT NULL,
    recipient_name VARCHAR(50)  NOT NULL,
    phone          VARCHAR(10)  NOT NULL,
    address        VARCHAR(200) NOT NULL,
    created_at     TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_order_recipients PRIMARY KEY (order_id),
    CONSTRAINT fk_order_recipients_order
        FOREIGN KEY (order_id) REFERENCES mercato_ordering.orders (order_id),
    CONSTRAINT chk_order_recipients_phone CHECK (phone ~ '^09[0-9]{8}$')
);

-- order_version makes the history gapless: version 1 is the creation, every transition adds one.
CREATE TABLE mercato_ordering.order_status_history (
    order_id       VARCHAR(64)  NOT NULL,
    order_version  BIGINT       NOT NULL,
    from_status    VARCHAR(24),
    to_status      VARCHAR(24)  NOT NULL,
    trigger_code   VARCHAR(32)  NOT NULL,
    actor_type     VARCHAR(16)  NOT NULL,
    actor_id       VARCHAR(128),
    reason         VARCHAR(500),
    correlation_id VARCHAR(128) NOT NULL,
    occurred_at    TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_order_status_history PRIMARY KEY (order_id, order_version),
    CONSTRAINT fk_order_status_history_order
        FOREIGN KEY (order_id) REFERENCES mercato_ordering.orders (order_id),
    CONSTRAINT chk_order_status_history_first CHECK ((order_version = 1) = (from_status IS NULL)),
    CONSTRAINT chk_order_status_history_actor CHECK (
        (actor_type IN ('BUYER', 'STAFF') AND actor_id IS NOT NULL)
        OR (actor_type IN ('SYSTEM', 'PAYMENT') AND actor_id IS NULL))
);

CREATE TABLE mercato_ordering.order_transition_rejections (
    rejection_id   BIGINT GENERATED ALWAYS AS IDENTITY,
    order_id       VARCHAR(64)  NOT NULL,
    current_status VARCHAR(24)  NOT NULL,
    trigger_code   VARCHAR(32)  NOT NULL,
    actor_type     VARCHAR(16)  NOT NULL,
    actor_id       VARCHAR(128) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    occurred_at    TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_order_transition_rejections PRIMARY KEY (rejection_id),
    CONSTRAINT fk_order_transition_rejections_order
        FOREIGN KEY (order_id) REFERENCES mercato_ordering.orders (order_id),
    CONSTRAINT chk_order_transition_rejections_actor CHECK (actor_type IN ('BUYER', 'STAFF'))
);

CREATE INDEX idx_order_transition_rejections_order
    ON mercato_ordering.order_transition_rejections (order_id, rejection_id);

-- Each payment is decided exactly once, whatever number of events report it.
CREATE TABLE mercato_ordering.payment_decisions (
    payment_id         VARCHAR(64) NOT NULL,
    checkout_id        VARCHAR(64) NOT NULL,
    order_id           VARCHAR(64) NOT NULL,
    decision           VARCHAR(16) NOT NULL,
    refund_reason      VARCHAR(32),
    amount_minor       BIGINT      NOT NULL,
    currency           VARCHAR(3)  NOT NULL,
    first_confirmed_at TIMESTAMPTZ NOT NULL,
    event_id           UUID        NOT NULL,
    decided_at         TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_payment_decisions PRIMARY KEY (payment_id),
    CONSTRAINT fk_payment_decisions_checkout
        FOREIGN KEY (checkout_id) REFERENCES mercato_ordering.checkout_sessions (checkout_id),
    CONSTRAINT fk_payment_decisions_order
        FOREIGN KEY (order_id) REFERENCES mercato_ordering.orders (order_id),
    CONSTRAINT chk_payment_decisions_outcome CHECK (
        (decision = 'SETTLED' AND refund_reason IS NULL)
        OR (decision = 'REFUND' AND refund_reason IS NOT NULL AND refund_reason IN (
            'DUPLICATE_PAYMENT', 'ORDER_CANCELLED', 'LATE_PAYMENT',
            'OUT_OF_STOCK', 'STOCK_NOT_RECOVERABLE'))),
    CONSTRAINT chk_payment_decisions_amount CHECK (amount_minor > 0)
);

-- Backstop for "at most one effective payment per checkout".
CREATE UNIQUE INDEX uq_payment_decisions_settled
    ON mercato_ordering.payment_decisions (checkout_id) WHERE decision = 'SETTLED';

-- Facts that must never change once written. order_recipients is left out: erasing personal data must stay possible.
CREATE FUNCTION mercato_ordering.prevent_mutation()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION '%.% is append-only; % is not permitted', TG_TABLE_SCHEMA, TG_TABLE_NAME, TG_OP;
END;
$$;

CREATE TRIGGER trg_order_items_prevent_mutation
    BEFORE UPDATE OR DELETE ON mercato_ordering.order_items
    FOR EACH ROW EXECUTE FUNCTION mercato_ordering.prevent_mutation();
CREATE TRIGGER trg_order_items_prevent_truncate
    BEFORE TRUNCATE ON mercato_ordering.order_items
    FOR EACH STATEMENT EXECUTE FUNCTION mercato_ordering.prevent_mutation();

CREATE TRIGGER trg_order_status_history_prevent_mutation
    BEFORE UPDATE OR DELETE ON mercato_ordering.order_status_history
    FOR EACH ROW EXECUTE FUNCTION mercato_ordering.prevent_mutation();
CREATE TRIGGER trg_order_status_history_prevent_truncate
    BEFORE TRUNCATE ON mercato_ordering.order_status_history
    FOR EACH STATEMENT EXECUTE FUNCTION mercato_ordering.prevent_mutation();

CREATE TRIGGER trg_payment_decisions_prevent_mutation
    BEFORE UPDATE OR DELETE ON mercato_ordering.payment_decisions
    FOR EACH ROW EXECUTE FUNCTION mercato_ordering.prevent_mutation();
CREATE TRIGGER trg_payment_decisions_prevent_truncate
    BEFORE TRUNCATE ON mercato_ordering.payment_decisions
    FOR EACH STATEMENT EXECUTE FUNCTION mercato_ordering.prevent_mutation();
