package io.github.joe830507.mercato.iam.internal.account;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.api.MercatoRole;
import io.github.joe830507.mercato.iam.internal.account.KeycloakStaffDirectory.StaffUser;
import io.github.joe830507.mercato.iam.internal.security.IamSecurityProperties;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.stereotype.Component;

/**
 * One-off command that copies existing staff from Keycloak into {@code accounts} and {@code account_roles}
 * (transition step 3). Runs only with {@code mercato.iam.staff-import.enabled=true}; the application then exits.
 *
 * <p>Safe to repeat: accounts that already exist are never changed, because by then the database decides who is
 * disabled and who holds which role. Differences are logged for a person to resolve.
 */
@Component("staffImportRunner")
@Conditional(StaffImportRunner.Enabled.class)
@EnableConfigurationProperties(StaffImportProperties.class)
class StaffImportRunner implements ApplicationRunner {

    static final String STAFF_ACCOUNT_IMPORT = "STAFF_ACCOUNT_IMPORT";

    /**
     * Accepts every spelling Spring converts to a boolean, such as {@code 1}, {@code yes} and {@code on}. Anything
     * else fails the start, so a typo never looks like a successful import.
     */
    static class Enabled implements Condition {

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return context.getEnvironment().getProperty("mercato.iam.staff-import.enabled", Boolean.class, false);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(StaffImportRunner.class);

    private final StaffImportProperties properties;
    private final IamSecurityProperties securityProperties;
    private final AccountRepository accounts;
    private final AccountCreator accountCreator;

    StaffImportRunner(
            StaffImportProperties properties,
            IamSecurityProperties securityProperties,
            AccountRepository accounts,
            AccountCreator accountCreator
    ) {
        this.properties = properties;
        this.securityProperties = securityProperties;
        this.accounts = accounts;
        this.accountCreator = accountCreator;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<StaffUser> users = new KeycloakStaffDirectory(
                securityProperties.getStaff().getIssuerUri(), properties.clientId(), properties.clientSecret()
        ).findAll();

        String correlationId = "staff-import-" + UUID.randomUUID();
        int created = 0;
        int different = 0;
        for (StaffUser user : users) {
            String status = user.enabled() ? AccountRepository.STATUS_ACTIVE : AccountRepository.STATUS_DISABLED;
            Set<String> roleCodes = roleCodes(user);
            if (roleCodes.isEmpty()) {
                log.warn("Staff user has neither ADMIN nor OPERATOR and gets no permissions: account={}", user.id());
            }
            if (accountCreator.createIfAbsent(
                    new AccountCreator.NewAccount(
                            user.id(), ActorRealm.STAFF, status, user.displayName(), user.email(), roleCodes),
                    STAFF_ACCOUNT_IMPORT, correlationId, null)) {
                created++;
            } else if (differs(user, status, roleCodes)) {
                different++;
            }
        }
        log.info("Staff import finished: total={}, created={}, unchanged={}, different={}, correlation_id={}",
                users.size(), created, users.size() - created, different, correlationId);
    }

    private boolean differs(StaffUser user, String status, Set<String> roleCodes) {
        Optional<AccountAuthorization> existing = accounts.findAuthorization(user.id(), ActorRealm.STAFF);
        if (existing.isPresent()
                && existing.get().status().equals(status)
                && existing.get().roleCodes().equals(roleCodes)) {
            return false;
        }
        log.warn("Staff account differs from Keycloak and was left alone: account={}, keycloak={} {}, database={} {}",
                user.id(), status, roleCodes,
                existing.map(AccountAuthorization::status).orElse("missing"),
                existing.map(AccountAuthorization::roleCodes).orElse(Set.of()));
        return true;
    }

    private static Set<String> roleCodes(StaffUser user) {
        return Stream.of(MercatoRole.ADMIN, MercatoRole.OPERATOR)
                .filter(role -> user.realmRoles().contains(role.roleName()))
                .map(MercatoRole::roleCode)
                .collect(Collectors.toUnmodifiableSet());
    }
}
