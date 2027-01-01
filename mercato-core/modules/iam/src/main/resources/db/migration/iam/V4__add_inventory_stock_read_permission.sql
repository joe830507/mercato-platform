INSERT INTO mercato_iam.permissions (permission_code, is_reserved, description, created_at)
VALUES ('inventory:stock:read', FALSE, '查詢庫存數量與流水帳', '2026-01-01T00:00:00Z')
ON CONFLICT (permission_code) DO NOTHING;

INSERT INTO mercato_iam.role_permissions (role_id, permission_code, allows_reserved, is_reserved, created_at)
SELECT r.role_id, 'inventory:stock:read', r.allows_reserved, FALSE, '2026-01-01T00:00:00Z'
FROM mercato_iam.roles r
WHERE r.role_code IN ('SUPER_ADMIN', 'OPS_ADMIN')
ON CONFLICT (role_id, permission_code) DO NOTHING;
