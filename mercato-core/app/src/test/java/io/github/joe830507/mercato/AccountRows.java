package io.github.joe830507.mercato;

import org.springframework.jdbc.core.JdbcTemplate;

/** Writes and counts IAM rows for tests. */
record AccountRows(JdbcTemplate jdbc) {

    void create(String accountId, String realm, String status, String... roleCodes) {
        jdbc.update("""
                INSERT INTO mercato_iam.accounts (account_id, realm_type, status, display_name, version, created_at, updated_at)
                VALUES (?, ?, ?, 'Test Account', 1, now(), now())
                """, accountId, realm, status);
        for (String roleCode : roleCodes) {
            jdbc.update("""
                    INSERT INTO mercato_iam.account_roles
                        (assignment_id, account_id, realm_type, role_id, scope_type, granted_by, created_at)
                    SELECT gen_random_uuid(), ?, ?, role_id, scope_type, 'SYSTEM', now()
                    FROM mercato_iam.roles WHERE role_code = ?
                    """, accountId, realm, roleCode);
        }
    }

    int accounts(String accountId) {
        return count("SELECT count(*) FROM mercato_iam.accounts WHERE account_id = ?", accountId);
    }

    int roles(String accountId) {
        return count("SELECT count(*) FROM mercato_iam.account_roles WHERE account_id = ?", accountId);
    }

    int audits(String action, String accountId) {
        return count("SELECT count(*) FROM mercato_iam.audit_logs WHERE action = '" + action
                + "' AND ? IN (resource_id, actor_id)", accountId);
    }

    private int count(String sql, String accountId) {
        return jdbc.queryForObject(sql, Integer.class, accountId);
    }
}
