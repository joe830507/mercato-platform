INSERT INTO mercato_iam.permissions (permission_code, is_reserved, description, created_at)
VALUES
    ('payment:own:create', FALSE, '發起自己的付款', '2026-01-01T00:00:00Z'),
    ('payment:own:read', FALSE, '查詢自己的付款', '2026-01-01T00:00:00Z'),
    ('payment:refund:read', FALSE, '查詢退款', '2026-01-01T00:00:00Z'),
    ('payment:refund:retry', FALSE, '重試退款', '2026-01-01T00:00:00Z'),
    ('payment:reconciliation:read', FALSE, '查詢對帳報告', '2026-01-01T00:00:00Z'),
    ('payment:reconciliation:run', FALSE, '執行對帳', '2026-01-01T00:00:00Z'),
    ('payment:reconciliation:resolve', FALSE, '處理對帳差異', '2026-01-01T00:00:00Z'),
    ('payment:refund:manual_settle', TRUE, '人工結案退款', '2026-01-01T00:00:00Z')
ON CONFLICT (permission_code) DO NOTHING;

INSERT INTO mercato_iam.role_permissions (role_id, permission_code, allows_reserved, is_reserved, created_at)
SELECT r.role_id, p.permission_code, r.allows_reserved, p.is_reserved, '2026-01-01T00:00:00Z'
FROM mercato_iam.roles r
JOIN mercato_iam.permissions p ON
    (r.role_code = 'BUYER' AND p.permission_code IN ('payment:own:create', 'payment:own:read'))
    OR (r.role_code IN ('SUPER_ADMIN', 'OPS_ADMIN') AND p.permission_code IN (
        'payment:refund:read', 'payment:refund:retry', 'payment:reconciliation:read',
        'payment:reconciliation:run', 'payment:reconciliation:resolve'))
    OR (r.role_code = 'SUPER_ADMIN' AND p.permission_code = 'payment:refund:manual_settle')
ON CONFLICT (role_id, permission_code) DO NOTHING;
