-- Identity, RBAC, Keycloak sync, and audit extensions (docs/iam/db-schema.md).
-- Flyway runs this file in one transaction, so any failure rolls everything back.
-- Timestamps have no DEFAULT on purpose: the application always supplies them from its Clock.

-- users_profile is not copied to accounts. No code ever wrote to it, so any row needs a human decision.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM mercato_iam.users_profile) THEN
        RAISE EXCEPTION 'mercato_iam.users_profile is not empty; resolve its rows manually before running V3';
    END IF;
END;
$$;

CREATE TABLE mercato_iam.accounts (
    account_id    VARCHAR(128) NOT NULL,
    realm_type    VARCHAR(16)  NOT NULL,
    status        VARCHAR(24)  NOT NULL,
    display_name  VARCHAR(128),
    email         VARCHAR(256),
    anonymized_at TIMESTAMPTZ,
    version       BIGINT       NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL,
    updated_at    TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_accounts PRIMARY KEY (account_id),
    CONSTRAINT uq_accounts_id_realm UNIQUE (account_id, realm_type),
    CONSTRAINT chk_accounts_realm_type CHECK (realm_type IN ('BUYER', 'STAFF')),
    CONSTRAINT chk_accounts_status_realm CHECK (
        status = 'ACTIVE'
        OR (realm_type = 'BUYER' AND status IN ('SUSPENDED', 'DEACTIVATED'))
        OR (realm_type = 'STAFF' AND status = 'DISABLED')
    ),
    CONSTRAINT chk_accounts_anonymized_at CHECK (anonymized_at IS NULL OR status = 'DEACTIVATED'),
    CONSTRAINT chk_accounts_version CHECK (version >= 1)
);

CREATE INDEX idx_accounts_list
    ON mercato_iam.accounts (realm_type, status, created_at DESC, account_id DESC);

CREATE INDEX idx_accounts_realm_created
    ON mercato_iam.accounts (realm_type, created_at DESC, account_id DESC);

CREATE INDEX idx_accounts_email_lower
    ON mercato_iam.accounts (lower(email));

CREATE TABLE mercato_iam.scope_types (
    scope_type  VARCHAR(32)  NOT NULL,
    description VARCHAR(256) NOT NULL,

    CONSTRAINT pk_scope_types PRIMARY KEY (scope_type)
);

CREATE TABLE mercato_iam.roles (
    role_id         UUID         NOT NULL,
    role_code       VARCHAR(64)  NOT NULL,
    realm_type      VARCHAR(16)  NOT NULL,
    scope_type      VARCHAR(32)  NOT NULL,
    display_name    VARCHAR(128) NOT NULL,
    is_system       BOOLEAN      NOT NULL,
    allows_reserved BOOLEAN      NOT NULL,
    version         BIGINT       NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL,
    updated_at      TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_roles PRIMARY KEY (role_id),
    CONSTRAINT uq_roles_code UNIQUE (role_code),
    CONSTRAINT uq_roles_id_realm_scope UNIQUE (role_id, realm_type, scope_type),
    CONSTRAINT uq_roles_id_reserved UNIQUE (role_id, allows_reserved),
    CONSTRAINT fk_roles_scope_type FOREIGN KEY (scope_type)
        REFERENCES mercato_iam.scope_types (scope_type),
    CONSTRAINT chk_roles_allows_reserved CHECK (allows_reserved = (role_code = 'SUPER_ADMIN')),
    CONSTRAINT chk_roles_realm_type CHECK (realm_type IN ('BUYER', 'STAFF')),
    CONSTRAINT chk_roles_version CHECK (version >= 1)
);

CREATE TABLE mercato_iam.permissions (
    permission_code VARCHAR(128) NOT NULL,
    is_reserved     BOOLEAN      NOT NULL,
    description     VARCHAR(256) NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_permissions PRIMARY KEY (permission_code),
    CONSTRAINT uq_permissions_code_reserved UNIQUE (permission_code, is_reserved)
);

-- Both flags are copies pinned by composite foreign keys, so false values cannot bypass the CHECK.
CREATE TABLE mercato_iam.role_permissions (
    role_id         UUID         NOT NULL,
    permission_code VARCHAR(128) NOT NULL,
    allows_reserved BOOLEAN      NOT NULL,
    is_reserved     BOOLEAN      NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_role_permissions PRIMARY KEY (role_id, permission_code),
    CONSTRAINT fk_role_permissions_role FOREIGN KEY (role_id, allows_reserved)
        REFERENCES mercato_iam.roles (role_id, allows_reserved),
    CONSTRAINT fk_role_permissions_permission FOREIGN KEY (permission_code, is_reserved)
        REFERENCES mercato_iam.permissions (permission_code, is_reserved),
    CONSTRAINT chk_role_permissions_reserved CHECK (NOT is_reserved OR allows_reserved)
);

-- Both composite foreign keys share realm_type, so no value can link an account to another realm's role.
CREATE TABLE mercato_iam.account_roles (
    assignment_id UUID         NOT NULL,
    account_id    VARCHAR(128) NOT NULL,
    realm_type    VARCHAR(16)  NOT NULL,
    role_id       UUID         NOT NULL,
    scope_type    VARCHAR(32)  NOT NULL,
    scope_id      VARCHAR(64),
    seller_id     VARCHAR(64)  GENERATED ALWAYS AS (CASE WHEN scope_type = 'SELLER' THEN scope_id END) STORED,
    granted_by    VARCHAR(128) NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_account_roles PRIMARY KEY (assignment_id),
    CONSTRAINT uq_account_roles_assignment UNIQUE NULLS NOT DISTINCT (account_id, role_id, scope_id),
    CONSTRAINT fk_account_roles_account FOREIGN KEY (account_id, realm_type)
        REFERENCES mercato_iam.accounts (account_id, realm_type),
    CONSTRAINT fk_account_roles_role FOREIGN KEY (role_id, realm_type, scope_type)
        REFERENCES mercato_iam.roles (role_id, realm_type, scope_type),
    CONSTRAINT fk_account_roles_seller FOREIGN KEY (seller_id)
        REFERENCES mercato_iam.sellers (seller_id),
    CONSTRAINT chk_account_roles_scope CHECK ((scope_type = 'PLATFORM') = (scope_id IS NULL))
);

CREATE INDEX idx_account_roles_role_account
    ON mercato_iam.account_roles (role_id, account_id);

-- At most one row per account: it records which version must be synced, it is not a queue of actions.
CREATE TABLE mercato_iam.keycloak_sync_tasks (
    account_id            VARCHAR(128) NOT NULL,
    requested_version     BIGINT       NOT NULL,
    synced_version        BIGINT       NOT NULL,
    logout_requested      BOOLEAN      NOT NULL,
    unlock_requested      BOOLEAN      NOT NULL,
    setup_email_requested BOOLEAN      NOT NULL,
    attempt_count         INTEGER      NOT NULL,
    next_attempt_at       TIMESTAMPTZ  NOT NULL,
    pending_since         TIMESTAMPTZ,
    lease_owner           VARCHAR(64),
    lease_until           TIMESTAMPTZ,
    last_error            VARCHAR(512),
    updated_at            TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_keycloak_sync_tasks PRIMARY KEY (account_id),
    CONSTRAINT fk_keycloak_sync_tasks_account FOREIGN KEY (account_id)
        REFERENCES mercato_iam.accounts (account_id),
    CONSTRAINT chk_keycloak_sync_tasks_version CHECK (synced_version >= 0 AND requested_version >= synced_version),
    CONSTRAINT chk_keycloak_sync_tasks_pending CHECK (
        (requested_version > synced_version) = (pending_since IS NOT NULL)
    ),
    CONSTRAINT chk_keycloak_sync_tasks_attempt CHECK (attempt_count >= 0),
    CONSTRAINT chk_keycloak_sync_tasks_lease CHECK ((lease_owner IS NULL) = (lease_until IS NULL))
);

CREATE INDEX idx_keycloak_sync_tasks_pending
    ON mercato_iam.keycloak_sync_tasks (next_attempt_at)
    WHERE requested_version > synced_version;

CREATE TABLE mercato_iam.keycloak_event_cursors (
    realm_type      VARCHAR(16) NOT NULL,
    stream          VARCHAR(16) NOT NULL,
    pulled_until    TIMESTAMPTZ,
    last_success_at TIMESTAMPTZ,
    lease_owner     VARCHAR(64),
    lease_until     TIMESTAMPTZ,

    CONSTRAINT pk_keycloak_event_cursors PRIMARY KEY (realm_type, stream),
    CONSTRAINT chk_keycloak_event_cursors_realm CHECK (realm_type IN ('BUYER', 'STAFF')),
    CONSTRAINT chk_keycloak_event_cursors_stream CHECK (stream IN ('USER', 'ADMIN')),
    CONSTRAINT chk_keycloak_event_cursors_lease CHECK ((lease_owner IS NULL) = (lease_until IS NULL))
);

-- Seeds use fixed identifiers and a deterministic UTC timestamp.
INSERT INTO mercato_iam.scope_types (scope_type, description)
VALUES ('PLATFORM', '整個平台，scope_id 必為空'),
       ('SELLER', '單一賣家，scope_id 為 seller_id');

INSERT INTO mercato_iam.roles
    (role_id, role_code, realm_type, scope_type, display_name, is_system, allows_reserved, version, created_at, updated_at)
VALUES
    ('019403f0-8a1c-7b2e-9c44-000000000001', 'SUPER_ADMIN', 'STAFF', 'PLATFORM', '超級管理員', TRUE, TRUE, 1,
     '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z'),
    ('019403f0-8a1c-7b2e-9c44-000000000002', 'OPS_ADMIN', 'STAFF', 'PLATFORM', '平台營運', FALSE, FALSE, 1,
     '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z'),
    ('019403f0-8a1c-7b2e-9c44-000000000003', 'BUYER', 'BUYER', 'PLATFORM', '買家', TRUE, FALSE, 1,
     '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z');

INSERT INTO mercato_iam.permissions (permission_code, is_reserved, description, created_at)
VALUES
    ('iam:account:read', FALSE, '查詢帳號', '2026-01-01T00:00:00Z'),
    ('iam:account:create', TRUE, '建立員工帳號', '2026-01-01T00:00:00Z'),
    ('iam:account:disable', TRUE, '停用與啟用員工帳號', '2026-01-01T00:00:00Z'),
    ('iam:account:suspend', TRUE, '停權與解封買家帳號', '2026-01-01T00:00:00Z'),
    ('iam:account:unlock', TRUE, '解除帳號鎖定', '2026-01-01T00:00:00Z'),
    ('iam:role:read', FALSE, '查詢角色與權限點', '2026-01-01T00:00:00Z'),
    ('iam:role:manage', TRUE, '管理角色、角色權限與角色指派', '2026-01-01T00:00:00Z'),
    ('audit:log:read', FALSE, '查詢審計紀錄', '2026-01-01T00:00:00Z'),
    ('outbox:event:read', FALSE, '查詢 Outbox 事件', '2026-01-01T00:00:00Z'),
    ('outbox:event:replay', FALSE, '重送 Outbox 事件', '2026-01-01T00:00:00Z'),
    ('catalog:product:read', FALSE, '後台查看任何狀態的商品', '2026-01-01T00:00:00Z'),
    ('catalog:product:write', FALSE, '建立、編輯、改價、新增與修改 SKU', '2026-01-01T00:00:00Z'),
    ('catalog:product:publish', FALSE, '上架、下架、封存、SKU 停售與恢復', '2026-01-01T00:00:00Z'),
    ('catalog:category:write', FALSE, '建立、更名、刪除分類', '2026-01-01T00:00:00Z'),
    ('inventory:stock:adjust', FALSE, '調整庫存', '2026-01-01T00:00:00Z'),
    ('order:read', FALSE, '後台查詢訂單', '2026-01-01T00:00:00Z'),
    ('order:ship', FALSE, '訂單出貨', '2026-01-01T00:00:00Z'),
    ('order:cancel', FALSE, '後台取消訂單', '2026-01-01T00:00:00Z'),
    ('iam:self:read', FALSE, '查詢自己的帳號', '2026-01-01T00:00:00Z'),
    ('iam:self:revoke_sessions', FALSE, '登出自己的所有裝置', '2026-01-01T00:00:00Z'),
    ('cart:own:manage', FALSE, '管理自己的購物車', '2026-01-01T00:00:00Z'),
    ('checkout:own:create', FALSE, '為自己結帳', '2026-01-01T00:00:00Z'),
    ('order:own:read', FALSE, '查詢自己的訂單', '2026-01-01T00:00:00Z'),
    ('order:own:cancel', FALSE, '取消自己的訂單', '2026-01-01T00:00:00Z');

-- Role and permission matrix from docs/design/iam.md section 7.1. Unknown codes yield NULL and fail NOT NULL.
INSERT INTO mercato_iam.role_permissions (role_id, permission_code, allows_reserved, is_reserved, created_at)
SELECT r.role_id, p.permission_code, r.allows_reserved, p.is_reserved, '2026-01-01T00:00:00Z'
FROM (VALUES
    ('SUPER_ADMIN', 'iam:account:read'),
    ('SUPER_ADMIN', 'iam:account:create'),
    ('SUPER_ADMIN', 'iam:account:disable'),
    ('SUPER_ADMIN', 'iam:account:suspend'),
    ('SUPER_ADMIN', 'iam:account:unlock'),
    ('SUPER_ADMIN', 'iam:role:read'),
    ('SUPER_ADMIN', 'iam:role:manage'),
    ('SUPER_ADMIN', 'audit:log:read'),
    ('SUPER_ADMIN', 'outbox:event:read'),
    ('SUPER_ADMIN', 'outbox:event:replay'),
    ('SUPER_ADMIN', 'catalog:product:read'),
    ('SUPER_ADMIN', 'catalog:product:write'),
    ('SUPER_ADMIN', 'catalog:product:publish'),
    ('SUPER_ADMIN', 'catalog:category:write'),
    ('SUPER_ADMIN', 'inventory:stock:adjust'),
    ('SUPER_ADMIN', 'order:read'),
    ('SUPER_ADMIN', 'order:ship'),
    ('SUPER_ADMIN', 'order:cancel'),
    ('SUPER_ADMIN', 'iam:self:read'),
    ('SUPER_ADMIN', 'iam:self:revoke_sessions'),
    ('OPS_ADMIN', 'outbox:event:read'),
    ('OPS_ADMIN', 'catalog:product:read'),
    ('OPS_ADMIN', 'catalog:product:write'),
    ('OPS_ADMIN', 'catalog:product:publish'),
    ('OPS_ADMIN', 'catalog:category:write'),
    ('OPS_ADMIN', 'inventory:stock:adjust'),
    ('OPS_ADMIN', 'order:read'),
    ('OPS_ADMIN', 'order:ship'),
    ('OPS_ADMIN', 'order:cancel'),
    ('OPS_ADMIN', 'iam:self:read'),
    ('OPS_ADMIN', 'iam:self:revoke_sessions'),
    ('BUYER', 'iam:self:read'),
    ('BUYER', 'iam:self:revoke_sessions'),
    ('BUYER', 'cart:own:manage'),
    ('BUYER', 'checkout:own:create'),
    ('BUYER', 'order:own:read'),
    ('BUYER', 'order:own:cancel')
) AS matrix (role_code, permission_code)
LEFT JOIN mercato_iam.roles r ON r.role_code = matrix.role_code
LEFT JOIN mercato_iam.permissions p ON p.permission_code = matrix.permission_code;

-- An empty pulled_until means the first pull has not happened yet.
INSERT INTO mercato_iam.keycloak_event_cursors (realm_type, stream)
VALUES ('BUYER', 'USER'), ('BUYER', 'ADMIN'), ('STAFF', 'USER'), ('STAFF', 'ADMIN');

-- The append-only trigger blocks UPDATE, so existing rows get source from its DEFAULT and keep occurred_at NULL.
ALTER TABLE mercato_iam.audit_logs
    ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT 'MERCATO',
    ADD COLUMN source_event_key VARCHAR(64),
    ADD COLUMN occurred_at TIMESTAMPTZ,
    DROP CONSTRAINT chk_audit_logs_outcome,
    ADD CONSTRAINT chk_audit_logs_outcome CHECK (outcome IN ('SUCCESS', 'DENIED', 'FAILED')),
    ADD CONSTRAINT chk_audit_logs_source CHECK (source IN ('MERCATO', 'KEYCLOAK')),
    ADD CONSTRAINT chk_audit_logs_source_event CHECK (
        (source = 'KEYCLOAK') = (source_event_key IS NOT NULL)
        AND (source = 'KEYCLOAK') = (occurred_at IS NOT NULL)
    );

CREATE INDEX idx_audit_logs_event_time
    ON mercato_iam.audit_logs ((COALESCE(occurred_at, created_at)) DESC, audit_id DESC);

CREATE UNIQUE INDEX uq_audit_logs_source_event
    ON mercato_iam.audit_logs (source, source_event_key)
    WHERE source_event_key IS NOT NULL;

-- Personal data lives apart from audit_logs so it can expire while the audit row stays immutable.
CREATE TABLE mercato_iam.audit_client_info (
    audit_id    UUID        NOT NULL,
    ip_address  VARCHAR(45),
    user_agent  VARCHAR(512),
    purge_after TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_audit_client_info PRIMARY KEY (audit_id),
    CONSTRAINT fk_audit_client_info_audit FOREIGN KEY (audit_id)
        REFERENCES mercato_iam.audit_logs (audit_id)
);

CREATE INDEX idx_audit_client_info_purge_after
    ON mercato_iam.audit_client_info (purge_after);

-- Uses database time, like the purge job, so both sides agree on what has expired.
CREATE FUNCTION mercato_iam.prevent_audit_client_info_mutation()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        IF OLD.purge_after <= now() THEN
            RETURN OLD;
        END IF;
        RAISE EXCEPTION 'mercato_iam.audit_client_info rows cannot be deleted before purge_after';
    END IF;
    RAISE EXCEPTION 'mercato_iam.audit_client_info does not permit %', TG_OP;
END;
$$;

CREATE TRIGGER trg_audit_client_info_prevent_mutation
    BEFORE UPDATE OR DELETE ON mercato_iam.audit_client_info
    FOR EACH ROW
    EXECUTE FUNCTION mercato_iam.prevent_audit_client_info_mutation();

CREATE TRIGGER trg_audit_client_info_prevent_truncate
    BEFORE TRUNCATE ON mercato_iam.audit_client_info
    FOR EACH STATEMENT
    EXECUTE FUNCTION mercato_iam.prevent_audit_client_info_mutation();
