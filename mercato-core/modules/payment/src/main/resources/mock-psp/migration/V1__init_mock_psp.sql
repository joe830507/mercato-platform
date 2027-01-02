-- Independent schema for the local/test Mock PSP (docs/design/payment.md §10.4).
-- Never placed under db/migration/ so ModuleFlywayConfiguration never runs it in production.
-- Timestamps have no DEFAULT on purpose: MockPspPaymentGateway always supplies them from the injected Clock.
-- No column stores raw card numbers, CVC, expiry dates, or paymentMethodToken values.

CREATE SCHEMA IF NOT EXISTS mercato_mock_psp;

CREATE TABLE mercato_mock_psp.transactions (
    transaction_id        VARCHAR(64) NOT NULL,
    kind                  VARCHAR(16) NOT NULL,
    merchant_reference    VARCHAR(64) NOT NULL,
    parent_transaction_id VARCHAR(64),
    amount_minor          BIGINT      NOT NULL,
    currency              VARCHAR(3)  NOT NULL,
    status                VARCHAR(16) NOT NULL,
    failure_code          VARCHAR(32),
    card_brand            VARCHAR(16),
    card_last4            VARCHAR(4),
    behavior              VARCHAR(32),
    resolve_at            TIMESTAMPTZ,
    resolved_status       VARCHAR(16),
    resolved_failure_code VARCHAR(32),
    processed_at          TIMESTAMPTZ,
    created_at            TIMESTAMPTZ NOT NULL,
    updated_at            TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_mock_psp_transactions PRIMARY KEY (transaction_id),
    CONSTRAINT chk_mock_psp_tx_kind CHECK (kind IN ('PAYMENT', 'REFUND')),
    CONSTRAINT chk_mock_psp_tx_status CHECK (status IN ('PROCESSING', 'SUCCEEDED', 'FAILED')),
    CONSTRAINT chk_mock_psp_tx_amount CHECK (amount_minor > 0),
    CONSTRAINT chk_mock_psp_tx_currency CHECK (currency ~ '^[A-Z]{3}$')
);

-- At most one active/succeeded transaction per merchant reference (paymentId or refundId).
CREATE UNIQUE INDEX uq_mock_psp_tx_active_reference
    ON mercato_mock_psp.transactions (kind, merchant_reference)
    WHERE status IN ('PROCESSING', 'SUCCEEDED');

-- At most one active/succeeded refund per parent payment transaction.
CREATE UNIQUE INDEX uq_mock_psp_tx_active_refund_per_payment
    ON mercato_mock_psp.transactions (parent_transaction_id)
    WHERE kind = 'REFUND' AND status IN ('PROCESSING', 'SUCCEEDED');

CREATE INDEX idx_mock_psp_tx_reference
    ON mercato_mock_psp.transactions (kind, merchant_reference, created_at DESC);

CREATE INDEX idx_mock_psp_tx_parent
    ON mercato_mock_psp.transactions (parent_transaction_id, created_at DESC)
    WHERE parent_transaction_id IS NOT NULL;

CREATE INDEX idx_mock_psp_tx_processed
    ON mercato_mock_psp.transactions (processed_at, transaction_id)
    WHERE status IN ('SUCCEEDED', 'FAILED') AND processed_at IS NOT NULL;

CREATE TABLE mercato_mock_psp.calls (
    call_id            BIGSERIAL   PRIMARY KEY,
    operation          VARCHAR(32) NOT NULL,
    merchant_reference VARCHAR(64),
    outcome            VARCHAR(32) NOT NULL,
    created_at         TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_mock_psp_calls_op_ref
    ON mercato_mock_psp.calls (operation, merchant_reference);

CREATE TABLE mercato_mock_psp.webhook_deliveries (
    delivery_id     VARCHAR(64) NOT NULL,
    event_id        VARCHAR(64) NOT NULL,
    event_type      VARCHAR(32) NOT NULL,
    payload_json    TEXT        NOT NULL,
    status          VARCHAR(16) NOT NULL,
    attempt_count   INTEGER     NOT NULL,
    next_attempt_at TIMESTAMPTZ NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL,
    updated_at      TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_mock_psp_webhook_deliveries PRIMARY KEY (delivery_id),
    CONSTRAINT chk_mock_psp_webhook_status CHECK (status IN ('PENDING', 'DELIVERED', 'FAILED')),
    CONSTRAINT chk_mock_psp_webhook_attempts CHECK (attempt_count >= 0)
);

CREATE INDEX idx_mock_psp_webhook_due
    ON mercato_mock_psp.webhook_deliveries (next_attempt_at, delivery_id)
    WHERE status = 'PENDING';
