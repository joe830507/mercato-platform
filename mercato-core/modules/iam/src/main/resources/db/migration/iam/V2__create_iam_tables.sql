-- Timestamps have no DEFAULT on purpose: the application always supplies them from its Clock.

CREATE TABLE mercato_iam.users_profile (
    subject_id   VARCHAR(128) NOT NULL,
    realm        VARCHAR(64)  NOT NULL,
    display_name VARCHAR(128),
    email        VARCHAR(256),
    status       VARCHAR(24)  NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL,
    updated_at   TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_users_profile PRIMARY KEY (subject_id),
    CONSTRAINT chk_users_profile_realm CHECK (realm IN ('mercato-buyer', 'mercato-staff')),
    CONSTRAINT chk_users_profile_status CHECK (status IN ('ACTIVE', 'SUSPENDED'))
);

CREATE TABLE mercato_iam.sellers (
    seller_id  VARCHAR(64)  NOT NULL,
    name       VARCHAR(128) NOT NULL,
    type       VARCHAR(24)  NOT NULL,
    status     VARCHAR(24)  NOT NULL,
    created_at TIMESTAMPTZ  NOT NULL,
    updated_at TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_sellers PRIMARY KEY (seller_id),
    CONSTRAINT chk_sellers_type CHECK (type IN ('SELF_OPERATED', 'THIRD_PARTY')),
    CONSTRAINT chk_sellers_status CHECK (status IN ('ACTIVE', 'SUSPENDED'))
);

-- Seed the P0 default self-operated seller with a deterministic UTC timestamp.
INSERT INTO mercato_iam.sellers (seller_id, name, type, status, created_at, updated_at)
VALUES ('sel_self_operated', 'Mercato Self-Operated', 'SELF_OPERATED', 'ACTIVE', '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z')
ON CONFLICT (seller_id) DO NOTHING;

-- Append-only audit log table: UPDATE and DELETE are blocked at the PostgreSQL trigger level.
CREATE TABLE mercato_iam.audit_logs (
    audit_id       UUID         NOT NULL,
    actor_id       VARCHAR(128) NOT NULL,
    actor_role     VARCHAR(64)  NOT NULL,
    actor_realm    VARCHAR(64)  NOT NULL,
    action         VARCHAR(128) NOT NULL,
    resource_type  VARCHAR(64)  NOT NULL,
    resource_id    VARCHAR(128) NOT NULL,
    outcome        VARCHAR(16)  NOT NULL,
    before_state   JSONB,
    after_state    JSONB,
    reason         VARCHAR(512),
    metadata       JSONB,
    correlation_id VARCHAR(128) NOT NULL,
    trace_id       VARCHAR(64),
    created_at     TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_audit_logs PRIMARY KEY (audit_id),
    CONSTRAINT chk_audit_logs_outcome CHECK (outcome IN ('SUCCESS', 'DENIED'))
);

CREATE INDEX idx_audit_logs_created_at
    ON mercato_iam.audit_logs (created_at DESC);

CREATE INDEX idx_audit_logs_actor_created
    ON mercato_iam.audit_logs (actor_id, created_at DESC);

CREATE INDEX idx_audit_logs_resource
    ON mercato_iam.audit_logs (resource_type, resource_id, created_at DESC);

CREATE INDEX idx_audit_logs_correlation
    ON mercato_iam.audit_logs (correlation_id);

-- Note: PostgreSQL triggers enforce append-only semantics for application roles
-- (blocking UPDATE, DELETE, and TRUNCATE), but do not defend against a DBA superuser.
CREATE FUNCTION mercato_iam.prevent_audit_log_mutation()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION 'mercato_iam.audit_logs is append-only; % is not permitted', TG_OP;
END;
$$;

CREATE TRIGGER trg_audit_logs_prevent_mutation
    BEFORE UPDATE OR DELETE ON mercato_iam.audit_logs
    FOR EACH ROW
    EXECUTE FUNCTION mercato_iam.prevent_audit_log_mutation();

CREATE TRIGGER trg_audit_logs_prevent_truncate
    BEFORE TRUNCATE ON mercato_iam.audit_logs
    FOR EACH STATEMENT
    EXECUTE FUNCTION mercato_iam.prevent_audit_log_mutation();
