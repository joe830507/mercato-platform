-- Timestamps have no DEFAULT on purpose: the application always supplies them from its Clock.
-- No column holds a card number, CVC, expiry date, payment method token, webhook body or secret.
-- Every CHECK is written so that it never evaluates to NULL, because PostgreSQL lets NULL pass.

-- One row per attempt to pay. The unique key is what makes a resent request charge only once.
CREATE TABLE mercato_payment.payments (
    payment_id              VARCHAR(64)  NOT NULL,
    checkout_id             VARCHAR(64)  NOT NULL,
    buyer_id                VARCHAR(128) NOT NULL,
    idempotency_key         VARCHAR(64)  NOT NULL,
    content_hash            VARCHAR(64)  NOT NULL,
    provider                VARCHAR(32)  NOT NULL,
    amount_minor            BIGINT       NOT NULL,
    currency                VARCHAR(3)   NOT NULL,
    payment_deadline_at     TIMESTAMPTZ  NOT NULL,
    status                  VARCHAR(16)  NOT NULL,
    failure_code            VARCHAR(32),
    review_reason           VARCHAR(32),
    provider_transaction_id VARCHAR(255),
    -- The provider's clock. Reconciliation uses it to pick the day; nothing else may read it.
    provider_processed_at   TIMESTAMPTZ,
    card_brand              VARCHAR(16),
    card_last4              VARCHAR(4),
    first_confirmed_at      TIMESTAMPTZ,
    query_count             INTEGER      NOT NULL,
    next_query_at           TIMESTAMPTZ,
    created_at              TIMESTAMPTZ  NOT NULL,
    updated_at              TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_payments PRIMARY KEY (payment_id),
    CONSTRAINT uq_payments_key UNIQUE (buyer_id, checkout_id, idempotency_key),
    CONSTRAINT uq_payments_provider_transaction UNIQUE (provider, provider_transaction_id),
    -- Target of the refund foreign key: a refund is always the full amount of its payment.
    CONSTRAINT uq_payments_refundable UNIQUE (payment_id, checkout_id, provider, amount_minor, currency),
    CONSTRAINT chk_payments_key CHECK (idempotency_key ~ '^[A-Za-z0-9_-]{1,64}$'),
    CONSTRAINT chk_payments_hash CHECK (content_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_payments_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_payments_amount CHECK (
        amount_minor > 0 AND (currency <> 'TWD' OR amount_minor % 100 = 0)),
    CONSTRAINT chk_payments_status CHECK (status IN ('PENDING', 'UNKNOWN', 'SUCCEEDED', 'FAILED')),
    CONSTRAINT chk_payments_succeeded CHECK (
        (status = 'SUCCEEDED') = (first_confirmed_at IS NOT NULL)
        AND (status = 'SUCCEEDED') = (provider_processed_at IS NOT NULL)
        AND (status <> 'SUCCEEDED' OR provider_transaction_id IS NOT NULL)),
    CONSTRAINT chk_payments_failed CHECK ((status = 'FAILED') = (failure_code IS NOT NULL)),
    CONSTRAINT chk_payments_review CHECK (
        review_reason IS NULL
        OR (review_reason = 'QUERY_WINDOW_EXCEEDED' AND status = 'UNKNOWN')
        OR (review_reason = 'SUCCESS_AFTER_FAILED' AND status = 'FAILED')
        OR (review_reason IN ('AMOUNT_MISMATCH', 'TRANSACTION_CONFLICT') AND status <> 'PENDING')),
    -- An unresolved payment is either queued for the next query or waiting for a person, never neither.
    CONSTRAINT chk_payments_query CHECK (
        query_count >= 0
        AND ((status = 'PENDING' AND next_query_at IS NOT NULL)
            OR (status = 'UNKNOWN' AND (next_query_at IS NULL) = (review_reason IS NOT NULL))
            OR (status IN ('SUCCEEDED', 'FAILED') AND next_query_at IS NULL))),
    CONSTRAINT chk_payments_card CHECK (
        (card_brand IS NULL OR card_brand ~ '^[A-Z_]{1,16}$')
        AND (card_last4 IS NULL OR card_last4 ~ '^[0-9]{4}$'))
);

CREATE INDEX idx_payments_checkout
    ON mercato_payment.payments (checkout_id, created_at DESC, payment_id DESC);
CREATE INDEX idx_payments_created ON mercato_payment.payments (created_at DESC, payment_id DESC);
CREATE INDEX idx_payments_status_created
    ON mercato_payment.payments (status, created_at DESC, payment_id DESC);
CREATE INDEX idx_payments_query_due
    ON mercato_payment.payments (next_query_at, payment_id) WHERE next_query_at IS NOT NULL;
CREATE INDEX idx_payments_processed
    ON mercato_payment.payments (provider, provider_processed_at) WHERE status = 'SUCCEEDED';

CREATE TABLE mercato_payment.refunds (
    refund_id             VARCHAR(64)  NOT NULL,
    payment_id            VARCHAR(64)  NOT NULL,
    checkout_id           VARCHAR(64)  NOT NULL,
    order_id              VARCHAR(64)  NOT NULL,
    provider              VARCHAR(32)  NOT NULL,
    amount_minor          BIGINT       NOT NULL,
    currency              VARCHAR(3)   NOT NULL,
    reason_code           VARCHAR(32)  NOT NULL,
    status                VARCHAR(16)  NOT NULL,
    -- Raised before each call, so a crash counts as an attempt.
    attempt_count         INTEGER      NOT NULL,
    auto_retry            BOOLEAN      NOT NULL,
    last_attempt_at       TIMESTAMPTZ,
    -- While a worker holds the lease this is also the time the lease ends.
    next_attempt_at       TIMESTAMPTZ,
    lease_token           UUID,
    provider_accepted_at  TIMESTAMPTZ,
    last_failure_code     VARCHAR(32),
    review_reason         VARCHAR(32),
    settlement_method     VARCHAR(16),
    provider_refund_id    VARCHAR(255),
    provider_processed_at TIMESTAMPTZ,
    external_reference_no VARCHAR(128),
    manual_reason         VARCHAR(500),
    settled_by            VARCHAR(128),
    completed_at          TIMESTAMPTZ,
    created_at            TIMESTAMPTZ  NOT NULL,
    updated_at            TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_refunds PRIMARY KEY (refund_id),
    -- At most one refund per payment, whatever number of commands arrive.
    CONSTRAINT uq_refunds_payment UNIQUE (payment_id),
    CONSTRAINT uq_refunds_provider_refund UNIQUE (provider, provider_refund_id),
    CONSTRAINT fk_refunds_payment
        FOREIGN KEY (payment_id, checkout_id, provider, amount_minor, currency)
        REFERENCES mercato_payment.payments (payment_id, checkout_id, provider, amount_minor, currency),
    CONSTRAINT chk_refunds_reason CHECK (reason_code IN (
        'ORDER_CANCELLED', 'DUPLICATE_PAYMENT', 'LATE_PAYMENT', 'OUT_OF_STOCK', 'STOCK_NOT_RECOVERABLE')),
    CONSTRAINT chk_refunds_status CHECK (status IN ('PENDING', 'PROCESSING', 'SUCCEEDED', 'MANUAL_REVIEW')),
    CONSTRAINT chk_refunds_attempts CHECK (
        attempt_count >= 0 AND (status <> 'PENDING' OR (attempt_count = 0 AND auto_retry))),
    -- An unfinished refund always has a next step; only a person moves it out of MANUAL_REVIEW.
    CONSTRAINT chk_refunds_schedule CHECK (
        (status IN ('PENDING', 'PROCESSING')) = (next_attempt_at IS NOT NULL)),
    CONSTRAINT chk_refunds_lease CHECK (lease_token IS NULL OR status = 'PROCESSING'),
    CONSTRAINT chk_refunds_manual_review CHECK (
        status <> 'MANUAL_REVIEW' OR (NOT auto_retry AND last_failure_code IS NOT NULL)),
    CONSTRAINT chk_refunds_review_reason CHECK (
        review_reason IS NULL
        OR (status = 'SUCCEEDED' AND review_reason IN ('PROVIDER_SUCCESS_AFTER_MANUAL', 'FAILED_AFTER_SUCCESS'))),
    CONSTRAINT chk_refunds_completed CHECK (
        (status = 'SUCCEEDED') = (completed_at IS NOT NULL)
        AND (status = 'SUCCEEDED') = (settlement_method IS NOT NULL)),
    CONSTRAINT chk_refunds_settlement CHECK (
        (settlement_method IS NULL
            AND external_reference_no IS NULL AND manual_reason IS NULL AND settled_by IS NULL)
        OR (settlement_method IS NOT NULL AND settlement_method = 'PROVIDER'
            AND provider_refund_id IS NOT NULL AND provider_processed_at IS NOT NULL
            AND external_reference_no IS NULL AND manual_reason IS NULL AND settled_by IS NULL)
        OR (settlement_method IS NOT NULL AND settlement_method = 'MANUAL'
            AND external_reference_no IS NOT NULL AND manual_reason IS NOT NULL AND settled_by IS NOT NULL
            AND char_length(external_reference_no) >= 3 AND char_length(manual_reason) >= 5
            AND external_reference_no !~ '[[:cntrl:]]' AND manual_reason !~ '[[:cntrl:]]'))
);

CREATE INDEX idx_refunds_due
    ON mercato_payment.refunds (next_attempt_at, refund_id) WHERE next_attempt_at IS NOT NULL;
CREATE INDEX idx_refunds_checkout ON mercato_payment.refunds (checkout_id);
CREATE INDEX idx_refunds_created ON mercato_payment.refunds (created_at DESC, refund_id DESC);
CREATE INDEX idx_refunds_status_created
    ON mercato_payment.refunds (status, created_at DESC, refund_id DESC);
CREATE INDEX idx_refunds_processed
    ON mercato_payment.refunds (provider, provider_processed_at) WHERE status = 'SUCCEEDED';

-- One row per verified notification. Provider event ids are strings, so InboxGuard (UUID) cannot hold them.
CREATE TABLE mercato_payment.payment_webhook_events (
    provider                VARCHAR(32)  NOT NULL,
    provider_event_id       VARCHAR(255) NOT NULL,
    body_hash               VARCHAR(64)  NOT NULL,
    event_type              VARCHAR(32)  NOT NULL,
    outcome                 VARCHAR(32)  NOT NULL,
    payment_id              VARCHAR(64),
    refund_id               VARCHAR(64),
    provider_transaction_id VARCHAR(255),
    amount_minor            BIGINT,
    currency                VARCHAR(3),
    signed_at               TIMESTAMPTZ  NOT NULL,
    received_at             TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_payment_webhook_events PRIMARY KEY (provider, provider_event_id),
    CONSTRAINT chk_payment_webhook_events_hash CHECK (body_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_payment_webhook_events_type CHECK (event_type IN (
        'PAYMENT_SUCCEEDED', 'PAYMENT_FAILED', 'REFUND_SUCCEEDED', 'REFUND_FAILED', 'UNSUPPORTED')),
    -- RECEIVED exists only inside the transaction that handles the notification.
    CONSTRAINT chk_payment_webhook_events_outcome CHECK (outcome IN (
        'RECEIVED', 'APPLIED', 'NO_CHANGE', 'UNSUPPORTED', 'TARGET_NOT_FOUND', 'AMOUNT_MISMATCH', 'CONFLICT'))
);

CREATE INDEX idx_payment_webhook_events_payment
    ON mercato_payment.payment_webhook_events (payment_id, received_at) WHERE payment_id IS NOT NULL;

-- Mutable: who is reconciling which day right now. The result lives in the tables below.
CREATE TABLE mercato_payment.reconciliation_runs (
    run_id       VARCHAR(64) NOT NULL,
    provider     VARCHAR(32) NOT NULL,
    target_date  DATE        NOT NULL,
    run_type     VARCHAR(16) NOT NULL,
    status       VARCHAR(16) NOT NULL,
    lease_token  UUID,
    lease_until  TIMESTAMPTZ,
    requested_by VARCHAR(128),
    failure_code VARCHAR(32),
    started_at   TIMESTAMPTZ NOT NULL,
    finished_at  TIMESTAMPTZ,

    CONSTRAINT pk_reconciliation_runs PRIMARY KEY (run_id),
    CONSTRAINT uq_reconciliation_runs_report UNIQUE (run_id, provider, target_date, run_type),
    CONSTRAINT chk_reconciliation_runs_type CHECK (
        (run_type = 'SCHEDULED' AND requested_by IS NULL)
        OR (run_type = 'MANUAL' AND requested_by IS NOT NULL)),
    CONSTRAINT chk_reconciliation_runs_state CHECK (
        (status = 'RUNNING' AND lease_token IS NOT NULL AND lease_until IS NOT NULL
            AND finished_at IS NULL AND failure_code IS NULL)
        OR (status = 'COMPLETED' AND lease_token IS NULL AND lease_until IS NULL
            AND finished_at IS NOT NULL AND failure_code IS NULL)
        OR (status = 'FAILED' AND lease_token IS NULL AND lease_until IS NULL
            AND finished_at IS NOT NULL AND failure_code IS NOT NULL))
);

-- Only one run per day at a time.
CREATE UNIQUE INDEX uq_reconciliation_runs_running
    ON mercato_payment.reconciliation_runs (provider, target_date) WHERE status = 'RUNNING';
CREATE INDEX idx_reconciliation_runs_date
    ON mercato_payment.reconciliation_runs (target_date DESC, started_at DESC, run_id DESC);

CREATE TABLE mercato_payment.reconciliation_reports (
    report_id                     VARCHAR(64) NOT NULL,
    run_id                        VARCHAR(64) NOT NULL,
    provider                      VARCHAR(32) NOT NULL,
    target_date                   DATE        NOT NULL,
    report_version                INTEGER     NOT NULL,
    run_type                      VARCHAR(16) NOT NULL,
    currency                      VARCHAR(3)  NOT NULL,
    local_payment_count           INTEGER     NOT NULL,
    local_payment_amount_minor    BIGINT      NOT NULL,
    local_refund_count            INTEGER     NOT NULL,
    local_refund_amount_minor     BIGINT      NOT NULL,
    provider_payment_count        INTEGER     NOT NULL,
    provider_payment_amount_minor BIGINT      NOT NULL,
    provider_refund_count         INTEGER     NOT NULL,
    provider_refund_amount_minor  BIGINT      NOT NULL,
    matched_count                 INTEGER     NOT NULL,
    discrepancy_count             INTEGER     NOT NULL,
    executed_at                   TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_reconciliation_reports PRIMARY KEY (report_id),
    CONSTRAINT uq_reconciliation_reports_run UNIQUE (run_id),
    CONSTRAINT uq_reconciliation_reports_version UNIQUE (provider, target_date, report_version),
    CONSTRAINT uq_reconciliation_reports_total UNIQUE (report_id, discrepancy_count),
    CONSTRAINT fk_reconciliation_reports_run
        FOREIGN KEY (run_id, provider, target_date, run_type)
        REFERENCES mercato_payment.reconciliation_runs (run_id, provider, target_date, run_type),
    CONSTRAINT chk_reconciliation_reports_counts CHECK (
        report_version >= 1
        AND local_payment_count >= 0 AND local_payment_amount_minor >= 0
        AND local_refund_count >= 0 AND local_refund_amount_minor >= 0
        AND provider_payment_count >= 0 AND provider_payment_amount_minor >= 0
        AND provider_refund_count >= 0 AND provider_refund_amount_minor >= 0
        AND matched_count >= 0 AND discrepancy_count >= 0)
);

-- line_no and discrepancy_total tie every line to the count in its report, so none can be added later.
CREATE TABLE mercato_payment.reconciliation_discrepancies (
    discrepancy_id          VARCHAR(64) NOT NULL,
    report_id               VARCHAR(64) NOT NULL,
    line_no                 INTEGER     NOT NULL,
    discrepancy_total       INTEGER     NOT NULL,
    discrepancy_type        VARCHAR(16) NOT NULL,
    record_kind             VARCHAR(16) NOT NULL,
    local_id                VARCHAR(64),
    local_amount_minor      BIGINT,
    local_currency          VARCHAR(3),
    local_status            VARCHAR(24),
    local_processed_at      TIMESTAMPTZ,
    -- Our id as the provider reports it. It may not exist on our side.
    provider_reference      VARCHAR(255),
    provider_transaction_id VARCHAR(255),
    provider_amount_minor   BIGINT,
    provider_currency       VARCHAR(3),
    provider_status         VARCHAR(16),
    provider_processed_at   TIMESTAMPTZ,

    CONSTRAINT pk_reconciliation_discrepancies PRIMARY KEY (discrepancy_id),
    CONSTRAINT uq_reconciliation_discrepancies_line UNIQUE (report_id, line_no),
    CONSTRAINT fk_reconciliation_discrepancies_report
        FOREIGN KEY (report_id, discrepancy_total)
        REFERENCES mercato_payment.reconciliation_reports (report_id, discrepancy_count),
    CONSTRAINT chk_reconciliation_discrepancies_line CHECK (line_no BETWEEN 1 AND discrepancy_total),
    CONSTRAINT chk_reconciliation_discrepancies_kind CHECK (record_kind IN ('PAYMENT', 'REFUND')),
    CONSTRAINT chk_reconciliation_discrepancies_snapshots CHECK (
        (discrepancy_type = 'MISSING_LOCAL'
            AND local_id IS NULL AND local_amount_minor IS NULL AND local_currency IS NULL
            AND local_status IS NULL AND local_processed_at IS NULL
            AND provider_transaction_id IS NOT NULL AND provider_amount_minor IS NOT NULL
            AND provider_currency IS NOT NULL AND provider_status IS NOT NULL
            AND provider_processed_at IS NOT NULL)
        OR (discrepancy_type = 'MISSING_PSP'
            AND local_id IS NOT NULL AND local_amount_minor IS NOT NULL AND local_currency IS NOT NULL
            AND local_status IS NOT NULL AND local_processed_at IS NOT NULL
            AND provider_reference IS NULL AND provider_amount_minor IS NULL
            AND provider_currency IS NULL AND provider_status IS NULL AND provider_processed_at IS NULL)
        OR (discrepancy_type IN ('AMOUNT_MISMATCH', 'STATUS_MISMATCH')
            AND local_id IS NOT NULL AND local_amount_minor IS NOT NULL AND local_currency IS NOT NULL
            AND local_status IS NOT NULL
            AND provider_transaction_id IS NOT NULL AND provider_amount_minor IS NOT NULL
            AND provider_currency IS NOT NULL AND provider_status IS NOT NULL
            AND provider_processed_at IS NOT NULL))
);

CREATE TABLE mercato_payment.reconciliation_resolutions (
    discrepancy_id  VARCHAR(64)  NOT NULL,
    resolution_note VARCHAR(500) NOT NULL,
    resolved_by     VARCHAR(128) NOT NULL,
    correlation_id  VARCHAR(128) NOT NULL,
    resolved_at     TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_reconciliation_resolutions PRIMARY KEY (discrepancy_id),
    CONSTRAINT fk_reconciliation_resolutions_discrepancy
        FOREIGN KEY (discrepancy_id) REFERENCES mercato_payment.reconciliation_discrepancies (discrepancy_id),
    CONSTRAINT chk_reconciliation_resolutions_note CHECK (
        char_length(resolution_note) >= 5 AND resolution_note !~ '[[:cntrl:]]')
);

-- Backstop for the state machines: whatever the code does, a payment never goes backwards and
-- first_confirmed_at never changes.
CREATE FUNCTION mercato_payment.guard_payment()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PENDING' THEN
            RAISE EXCEPTION 'payment % must start as PENDING', NEW.payment_id;
        END IF;
        RETURN NEW;
    END IF;
    IF (NEW.payment_id, NEW.checkout_id, NEW.buyer_id, NEW.idempotency_key, NEW.content_hash, NEW.provider,
        NEW.amount_minor, NEW.currency, NEW.payment_deadline_at, NEW.created_at)
        IS DISTINCT FROM
       (OLD.payment_id, OLD.checkout_id, OLD.buyer_id, OLD.idempotency_key, OLD.content_hash, OLD.provider,
        OLD.amount_minor, OLD.currency, OLD.payment_deadline_at, OLD.created_at)
        OR (OLD.first_confirmed_at IS NOT NULL AND NEW.first_confirmed_at IS DISTINCT FROM OLD.first_confirmed_at)
        OR (OLD.provider_transaction_id IS NOT NULL
            AND NEW.provider_transaction_id IS DISTINCT FROM OLD.provider_transaction_id)
        OR (OLD.provider_processed_at IS NOT NULL
            AND NEW.provider_processed_at IS DISTINCT FROM OLD.provider_processed_at) THEN
        RAISE EXCEPTION 'payment %: a fixed field cannot change', OLD.payment_id;
    END IF;
    IF NEW.status <> OLD.status AND NOT (
        (OLD.status = 'PENDING' AND NEW.status IN ('UNKNOWN', 'SUCCEEDED', 'FAILED'))
        OR (OLD.status = 'UNKNOWN' AND NEW.status IN ('SUCCEEDED', 'FAILED'))) THEN
        RAISE EXCEPTION 'payment %: % to % is not permitted', OLD.payment_id, OLD.status, NEW.status;
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION mercato_payment.guard_refund()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PENDING' THEN
            RAISE EXCEPTION 'refund % must start as PENDING', NEW.refund_id;
        END IF;
        -- SUCCEEDED is final, so this stays true once it has been seen.
        IF NOT EXISTS (SELECT 1 FROM mercato_payment.payments p
                       WHERE p.payment_id = NEW.payment_id AND p.status = 'SUCCEEDED') THEN
            RAISE EXCEPTION 'refund %: payment % has not succeeded', NEW.refund_id, NEW.payment_id;
        END IF;
        RETURN NEW;
    END IF;
    IF (NEW.refund_id, NEW.payment_id, NEW.checkout_id, NEW.order_id, NEW.provider, NEW.amount_minor,
        NEW.currency, NEW.reason_code, NEW.created_at)
        IS DISTINCT FROM
       (OLD.refund_id, OLD.payment_id, OLD.checkout_id, OLD.order_id, OLD.provider, OLD.amount_minor,
        OLD.currency, OLD.reason_code, OLD.created_at)
        OR (OLD.status = 'SUCCEEDED' AND
            (NEW.settlement_method, NEW.completed_at, NEW.external_reference_no, NEW.manual_reason, NEW.settled_by)
            IS DISTINCT FROM
            (OLD.settlement_method, OLD.completed_at, OLD.external_reference_no, OLD.manual_reason, OLD.settled_by))
    THEN
        RAISE EXCEPTION 'refund %: a fixed field cannot change', OLD.refund_id;
    END IF;
    IF NEW.status <> OLD.status AND NOT (
        (OLD.status = 'PENDING' AND NEW.status IN ('PROCESSING', 'SUCCEEDED'))
        OR (OLD.status = 'PROCESSING' AND NEW.status IN ('SUCCEEDED', 'MANUAL_REVIEW'))
        OR (OLD.status = 'MANUAL_REVIEW' AND NEW.status IN ('PROCESSING', 'SUCCEEDED'))) THEN
        RAISE EXCEPTION 'refund %: % to % is not permitted', OLD.refund_id, OLD.status, NEW.status;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_payments_guard
    BEFORE INSERT OR UPDATE ON mercato_payment.payments
    FOR EACH ROW EXECUTE FUNCTION mercato_payment.guard_payment();
CREATE TRIGGER trg_refunds_guard
    BEFORE INSERT OR UPDATE ON mercato_payment.refunds
    FOR EACH ROW EXECUTE FUNCTION mercato_payment.guard_refund();

-- A report is written together with all of its lines. Checked once, at commit.
CREATE FUNCTION mercato_payment.check_report_complete()
RETURNS trigger
LANGUAGE plpgsql
AS $$
DECLARE
    lines BIGINT;
BEGIN
    SELECT count(*) INTO lines
    FROM mercato_payment.reconciliation_discrepancies d WHERE d.report_id = NEW.report_id;
    IF lines <> NEW.discrepancy_count THEN
        RAISE EXCEPTION 'report % has % lines, expected %', NEW.report_id, lines, NEW.discrepancy_count;
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER trg_reconciliation_reports_complete
    AFTER INSERT ON mercato_payment.reconciliation_reports
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION mercato_payment.check_report_complete();

CREATE FUNCTION mercato_payment.prevent_mutation()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION '%.%: % is not permitted', TG_TABLE_SCHEMA, TG_TABLE_NAME, TG_OP;
END;
$$;

-- Financial records are never removed.
CREATE TRIGGER trg_payments_prevent_delete
    BEFORE DELETE ON mercato_payment.payments
    FOR EACH ROW EXECUTE FUNCTION mercato_payment.prevent_mutation();
CREATE TRIGGER trg_payments_prevent_truncate
    BEFORE TRUNCATE ON mercato_payment.payments
    FOR EACH STATEMENT EXECUTE FUNCTION mercato_payment.prevent_mutation();
CREATE TRIGGER trg_refunds_prevent_delete
    BEFORE DELETE ON mercato_payment.refunds
    FOR EACH ROW EXECUTE FUNCTION mercato_payment.prevent_mutation();
CREATE TRIGGER trg_refunds_prevent_truncate
    BEFORE TRUNCATE ON mercato_payment.refunds
    FOR EACH STATEMENT EXECUTE FUNCTION mercato_payment.prevent_mutation();

-- Written once, never changed.
CREATE TRIGGER trg_reconciliation_reports_prevent_mutation
    BEFORE UPDATE OR DELETE ON mercato_payment.reconciliation_reports
    FOR EACH ROW EXECUTE FUNCTION mercato_payment.prevent_mutation();
CREATE TRIGGER trg_reconciliation_reports_prevent_truncate
    BEFORE TRUNCATE ON mercato_payment.reconciliation_reports
    FOR EACH STATEMENT EXECUTE FUNCTION mercato_payment.prevent_mutation();
CREATE TRIGGER trg_reconciliation_discrepancies_prevent_mutation
    BEFORE UPDATE OR DELETE ON mercato_payment.reconciliation_discrepancies
    FOR EACH ROW EXECUTE FUNCTION mercato_payment.prevent_mutation();
CREATE TRIGGER trg_reconciliation_discrepancies_prevent_truncate
    BEFORE TRUNCATE ON mercato_payment.reconciliation_discrepancies
    FOR EACH STATEMENT EXECUTE FUNCTION mercato_payment.prevent_mutation();
CREATE TRIGGER trg_reconciliation_resolutions_prevent_mutation
    BEFORE UPDATE OR DELETE ON mercato_payment.reconciliation_resolutions
    FOR EACH ROW EXECUTE FUNCTION mercato_payment.prevent_mutation();
CREATE TRIGGER trg_reconciliation_resolutions_prevent_truncate
    BEFORE TRUNCATE ON mercato_payment.reconciliation_resolutions
    FOR EACH STATEMENT EXECUTE FUNCTION mercato_payment.prevent_mutation();
