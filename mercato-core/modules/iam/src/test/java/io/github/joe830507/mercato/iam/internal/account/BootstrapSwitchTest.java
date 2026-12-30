package io.github.joe830507.mercato.iam.internal.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;

import io.github.joe830507.mercato.iam.internal.sync.KeycloakStaffUsers;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakSyncRequests;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;

/** Only starts the context, so the bootstrap itself never runs. */
class BootstrapSwitchTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(AccountAdminRepository.class, () -> mock(AccountAdminRepository.class))
            .withBean(AccountCreator.class, () -> mock(AccountCreator.class))
            .withBean(AccountLocks.class, () -> mock(AccountLocks.class))
            .withBean(KeycloakStaffUsers.class, () -> mock(KeycloakStaffUsers.class))
            .withBean(KeycloakSyncRequests.class, () -> mock(KeycloakSyncRequests.class))
            .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
            .withBean(Clock.class, Clock::systemUTC)
            .withUserConfiguration(BootstrapRunner.class);

    @ParameterizedTest
    @ValueSource(strings = {"true", "1", "yes", "on"})
    void everySpellingOfTrueEnablesTheBootstrap(String value) {
        runner.withPropertyValues("mercato.iam.bootstrap.enabled=" + value)
                .run(context -> assertThat(context).hasBean("bootstrapRunner"));
    }

    @Test
    void bootstrapIsOffByDefaultAndATypoFailsTheStart() {
        runner.run(context -> assertThat(context).doesNotHaveBean("bootstrapRunner"));
        assertThat(catchThrowable(() -> runner
                .withPropertyValues("mercato.iam.bootstrap.enabled=ture")
                .run(context -> assertThat(context).hasNotFailed()))).isNotNull();
    }

    @Test
    void theEmailStaysOutOfLogs() {
        assertThat(new BootstrapProperties(true, "admin@example.com").toString()).doesNotContain("admin@");
    }
}
