-- Reliable Events (P0a Item 2): Transactional Outbox & Idempotent Inbox tables.
-- Schema-owned by libs/outbox-core; auto-migrated by ModuleFlywayConfiguration into mercato_outbox.
-- Note: No DEFAULT NOW() / CURRENT_TIMESTAMP on timestamp columns; all timestamps are supplied
-- explicitly by application code via the injected Clock (per docs/mercato.md Section 3 & 8).

CREATE SCHEMA IF NOT EXISTS mercato_outbox;

-- 1. Publisher side: Transactional Outbox table
CREATE TABLE mercato_outbox.outbox_events (
    sequence_id       BIGINT       GENERATED ALWAYS AS IDENTITY NOT NULL UNIQUE,
    event_id          UUID         PRIMARY KEY,
    aggregate_type    VARCHAR(64)  NOT NULL,
    aggregate_id      VARCHAR(64)  NOT NULL,
    partition_key     VARCHAR(64)  NOT NULL,
    aggregate_version BIGINT       NOT NULL,
    event_type        VARCHAR(128) NOT NULL,
    schema_version    INTEGER      NOT NULL DEFAULT 1,
    topic             VARCHAR(128) NOT NULL,
    idempotency_key   VARCHAR(192) NOT NULL,
    correlation_id    VARCHAR(128) NOT NULL,
    causation_id      VARCHAR(128),
    traceparent       VARCHAR(128),
    payload           JSONB        NOT NULL,
    status            VARCHAR(20)  NOT NULL DEFAULT 'PENDING',
    retry_count       INTEGER      NOT NULL DEFAULT 0,
    next_retry_at     TIMESTAMPTZ  NOT NULL,
    last_error        TEXT,
    occurred_at       TIMESTAMPTZ  NOT NULL,
    published_at      TIMESTAMPTZ,
    created_at        TIMESTAMPTZ  NOT NULL,

    CONSTRAINT uq_outbox_idempotency UNIQUE (idempotency_key),
    CONSTRAINT chk_outbox_status CHECK (status IN ('PENDING', 'PUBLISHED', 'FAILED'))
);

CREATE INDEX idx_outbox_pending_poll
    ON mercato_outbox.outbox_events (next_retry_at, sequence_id)
    WHERE status = 'PENDING';

CREATE INDEX idx_outbox_pending_sequence
    ON mercato_outbox.outbox_events (sequence_id)
    WHERE status = 'PENDING';

CREATE INDEX idx_outbox_partition_active
    ON mercato_outbox.outbox_events (topic, partition_key, sequence_id)
    WHERE status IN ('PENDING', 'FAILED');

-- 2. Consumer side: Idempotent Inbox table
CREATE TABLE mercato_outbox.processed_events (
    consumer_group VARCHAR(128) NOT NULL,
    event_id       UUID         NOT NULL,
    event_type     VARCHAR(128) NOT NULL,
    processed_at   TIMESTAMPTZ  NOT NULL,

    PRIMARY KEY (consumer_group, event_id)
);
