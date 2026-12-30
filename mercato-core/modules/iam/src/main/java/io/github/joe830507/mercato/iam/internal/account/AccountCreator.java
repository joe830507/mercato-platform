package io.github.joe830507.mercato.iam.internal.account;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Creates an account, its {@code PLATFORM} roles and the audit entry in one transaction. */
@Component
class AccountCreator {

    private static final String SYSTEM = "SYSTEM";
    private static final int MAX_ACCOUNT_ID_LENGTH = 128;
    private static final int MAX_DISPLAY_NAME_LENGTH = 128;
    private static final int MAX_EMAIL_LENGTH = 256;

    record NewAccount(
            String accountId,
            ActorRealm realm,
            String status,
            String displayName,
            String email,
            Collection<String> roleCodes
    ) {
    }

    private final AccountRepository accounts;
    private final AuditLogWriter auditLogWriter;

    AccountCreator(AccountRepository accounts, AuditLogWriter auditLogWriter) {
        this.accounts = accounts;
        this.auditLogWriter = auditLogWriter;
    }

    /** As below, on behalf of the system. */
    @Transactional
    public boolean createIfAbsent(NewAccount account, String auditAction, String correlationId, String traceId) {
        return createIfAbsent(account, SYSTEM, AuditLogEntry.builder()
                .actorId(SYSTEM)
                .actorRole(SYSTEM)
                .actorRealm(SYSTEM)
                .action(auditAction)
                .correlationId(correlationId)
                .traceId(traceId));
    }

    /**
     * Does nothing and returns {@code false} if the account exists, even without roles: adding them back
     * could restore a role someone withdrew.
     *
     * @param audit who creates the account and why; the account itself is filled in here
     */
    @Transactional
    public boolean createIfAbsent(NewAccount account, String grantedBy, AuditLogEntry.Builder audit) {
        if (account.accountId().length() > MAX_ACCOUNT_ID_LENGTH) {
            return false;
        }
        boolean created = accounts.createIfAbsent(
                account.accountId(),
                account.realm(),
                account.status(),
                AccountRepository.fit(account.displayName(), MAX_DISPLAY_NAME_LENGTH),
                fittingEmail(account.email())
        );
        if (!created) {
            return false;
        }
        List<String> roleCodes = account.roleCodes().stream().distinct().sorted().toList();
        for (String roleCode : roleCodes) {
            if (!accounts.assignRole(account.accountId(), account.realm(), roleCode, null, grantedBy)) {
                throw new IllegalStateException("Role does not exist: " + roleCode);
            }
        }

        Map<String, Object> afterState = new LinkedHashMap<>();
        afterState.put("status", account.status());
        afterState.put("roleCode", roleCodes);
        afterState.put("scopeType", "PLATFORM");
        afterState.put("version", 1);
        auditLogWriter.recordSuccess(audit
                .resourceType("account")
                .resourceId(account.accountId())
                .afterState(afterState)
                .build());
        return true;
    }

    /** A cut-off address would be someone else's or nobody's, so one that does not fit is not stored. */
    private static String fittingEmail(String email) {
        return email != null && email.length() > MAX_EMAIL_LENGTH ? null : AccountRepository.fit(email, MAX_EMAIL_LENGTH);
    }
}
