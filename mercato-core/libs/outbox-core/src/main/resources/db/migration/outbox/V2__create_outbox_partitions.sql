-- Reliable Events (Batch 2 B1): Lease-based partition head table for O(active partitions) polling
-- and non-overlapping short-transaction relay execution.
-- Note: All timestamps are supplied explicitly by application code via the injected Clock.

CREATE TABLE mercato_outbox.outbox_partitions (
    topic            VARCHAR(128) NOT NULL,
    partition_key    VARCHAR(64)  NOT NULL,
    head_sequence_id BIGINT,
    status           VARCHAR(16)  NOT NULL,
    next_retry_at    TIMESTAMPTZ,
    lease_until      TIMESTAMPTZ,
    lease_owner      VARCHAR(128),
    updated_at       TIMESTAMPTZ  NOT NULL,

    PRIMARY KEY (topic, partition_key),
    CONSTRAINT chk_outbox_partitions_status
        CHECK (status IN ('ACTIVE', 'BLOCKED', 'IDLE')),
    CONSTRAINT chk_outbox_partitions_head
        CHECK (
            (status = 'IDLE' AND head_sequence_id IS NULL)
            OR (status IN ('ACTIVE', 'BLOCKED') AND head_sequence_id IS NOT NULL)
        ),
    CONSTRAINT chk_outbox_partitions_next_retry
        CHECK (
            (status = 'ACTIVE' AND next_retry_at IS NOT NULL)
            OR (status = 'IDLE' AND next_retry_at IS NULL)
            OR (status = 'BLOCKED')
        )
);

CREATE INDEX idx_outbox_partitions_active_head
    ON mercato_outbox.outbox_partitions (head_sequence_id)
    WHERE status = 'ACTIVE';

-- Backfill existing active/blocked partitions from outbox_events without database clock functions.
INSERT INTO mercato_outbox.outbox_partitions (
    topic,
    partition_key,
    head_sequence_id,
    status,
    next_retry_at,
    lease_until,
    lease_owner,
    updated_at
)
SELECT DISTINCT ON (topic, partition_key)
    topic,
    partition_key,
    sequence_id AS head_sequence_id,
    CASE WHEN status = 'FAILED' THEN 'BLOCKED' ELSE 'ACTIVE' END AS status,
    CASE WHEN status = 'FAILED' THEN NULL ELSE next_retry_at END AS next_retry_at,
    NULL AS lease_until,
    NULL AS lease_owner,
    COALESCE(next_retry_at, occurred_at) AS updated_at
FROM mercato_outbox.outbox_events
WHERE status IN ('PENDING', 'FAILED')
ORDER BY topic, partition_key, sequence_id ASC;

-- Keep planner statistics fresh on high-churn outbox_events table.
ALTER TABLE mercato_outbox.outbox_events
    SET (autovacuum_analyze_scale_factor = 0.02, autovacuum_analyze_threshold = 100);
