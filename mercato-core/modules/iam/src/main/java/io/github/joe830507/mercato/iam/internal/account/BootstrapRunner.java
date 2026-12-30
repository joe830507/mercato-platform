package io.github.joe830507.mercato.iam.internal.account;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.MercatoRole;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakStaffUsers;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakStaffUsers.StaffUser;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakSyncRequests;
import java.time.Clock;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * One-off command that creates the first {@code SUPER_ADMIN} (section 5.5 of the IAM design). Runs only with
 * {@code mercato.iam.bootstrap.enabled=true}; the application then exits. The regularly running application enables
 * the user and sends the setup email, so no password ever passes through here.
 *
 * <p>Safe to repeat, also at the same time: it does nothing once anyone holds the role.
 */
@Component("bootstrapRunner")
@Conditional(BootstrapRunner.Enabled.class)
@EnableConfigurationProperties(BootstrapProperties.class)
class BootstrapRunner implements ApplicationRunner {

    private static final String SYSTEM = "SYSTEM";
    private static final Logger log = LoggerFactory.getLogger(BootstrapRunner.class);

    /** Accepts every spelling Spring converts to a boolean. Anything else fails the start. */
    static class Enabled implements Condition {

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return context.getEnvironment().getProperty("mercato.iam.bootstrap.enabled", Boolean.class, false);
        }
    }

    private final BootstrapProperties properties;
    private final AccountAdminRepository repository;
    private final AccountCreator accountCreator;
    private final AccountLocks locks;
    private final KeycloakStaffUsers keycloakUsers;
    private final KeycloakSyncRequests syncRequests;
    private final TransactionTemplate transaction;
    private final Clock clock;

    BootstrapRunner(
            BootstrapProperties properties,
            AccountAdminRepository repository,
            AccountCreator accountCreator,
            AccountLocks locks,
            KeycloakStaffUsers keycloakUsers,
            KeycloakSyncRequests syncRequests,
            PlatformTransactionManager transactionManager,
            Clock clock
    ) {
        this.properties = properties;
        this.repository = repository;
        this.accountCreator = accountCreator;
        this.locks = locks;
        this.keycloakUsers = keycloakUsers;
        this.syncRequests = syncRequests;
        this.transaction = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    @Override
    public void run(ApplicationArguments args) {
        String roleCode = MercatoRole.ADMIN.roleCode();
        if (repository.isRoleAssigned(roleCode)) {
            log.info("Bootstrap skipped: a {} already exists", roleCode);
            return;
        }
        if (properties.email() == null || properties.email().isBlank()) {
            throw new IllegalStateException("mercato.iam.bootstrap.email is required for the bootstrap");
        }
        String email = properties.email().strip().toLowerCase(Locale.ROOT);
        StaffUser user = keycloakUsers.findOrCreateDisabled(email);

        String correlationId = "bootstrap-" + UUID.randomUUID();
        boolean created = Boolean.TRUE.equals(transaction.execute(status -> {
            locks.lockForStaffCreation();
            // Another bootstrap may have finished in the meantime.
            if (repository.isRoleAssigned(roleCode)) {
                return false;
            }
            if (!user.unused() || !accountCreator.createIfAbsent(
                    new AccountCreator.NewAccount(user.accountId(), ActorRealm.STAFF,
                            AccountRepository.STATUS_ACTIVE, null, email, List.of(roleCode)),
                    SYSTEM, AuditLogEntry.builder()
                            .actorId(SYSTEM)
                            .actorRole(SYSTEM)
                            .actorRealm(SYSTEM)
                            .action(StaffAccountService.STAFF_ACCOUNT_CREATE)
                            .reason("Bootstrap of the first " + roleCode)
                            .correlationId(correlationId))) {
                throw new IllegalStateException(
                        "The bootstrap email already belongs to a staff user; use another one or import existing staff");
            }
            syncRequests.request(user.accountId(), KeycloakSyncRequests.Action.SEND_SETUP_EMAIL, clock.instant());
            return true;
        }));
        if (created) {
            log.info("Bootstrap created the first {}: account={}, correlation_id={}",
                    roleCode, user.accountId(), correlationId);
        } else {
            log.info("Bootstrap skipped: a {} was created at the same time", roleCode);
        }
    }
}
