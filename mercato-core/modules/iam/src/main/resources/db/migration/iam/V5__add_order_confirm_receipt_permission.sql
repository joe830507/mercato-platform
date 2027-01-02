INSERT INTO mercato_iam.permissions (permission_code, is_reserved, description, created_at)
VALUES ('order:own:confirm_receipt', FALSE, '確認自己的訂單已收貨', '2026-01-01T00:00:00Z')
ON CONFLICT (permission_code) DO NOTHING;

INSERT INTO mercato_iam.role_permissions (role_id, permission_code, allows_reserved, is_reserved, created_at)
SELECT r.role_id, 'order:own:confirm_receipt', r.allows_reserved, FALSE, '2026-01-01T00:00:00Z'
FROM mercato_iam.roles r
WHERE r.role_code = 'BUYER'
ON CONFLICT (role_id, permission_code) DO NOTHING;
