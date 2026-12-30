package io.github.joe830507.mercato.iam.internal.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;

import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.internal.account.SessionRevocationService;
import io.github.joe830507.mercato.iam.internal.security.IamSecurityProperties;
import io.github.joe830507.mercato.iam.internal.web.SessionRevocationController;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** Only starts the context without {@code ApplicationReadyEvent}, so the worker itself never runs. */
class KeycloakSyncSwitchTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(IamSecurityProperties.class)
    static class SecurityProperties {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(KeycloakSyncTaskRepository.class, () -> mock(KeycloakSyncTaskRepository.class))
            .withBean(SessionRevocationService.class, () -> mock(SessionRevocationService.class))
            .withBean(ActorContext.class, () -> mock(ActorContext.class))
            .withBean(ObjectMapper.class, () -> JsonMapper.builder().build())
            .withBean(Clock.class, Clock::systemUTC)
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withUserConfiguration(
                    SecurityProperties.class, KeycloakSyncConfiguration.class, SessionRevocationController.class);

    private final ApplicationContextRunner configured = runner.withPropertyValues(
            "mercato.security.authorization-source=database",
            "mercato.iam.sync.buyer-client-secret=test-only",
            "mercato.iam.sync.staff-client-secret=test-only");

    @ParameterizedTest
    @ValueSource(strings = {"true", "1", "yes", "on"})
    void everySpellingOfTrueEnablesTheSyncAndItsEndpoints(String value) {
        configured.withPropertyValues("mercato.iam.sync.enabled=" + value)
                .run(context -> assertThat(context)
                        .hasSingleBean(KeycloakSyncWorker.class)
                        .hasSingleBean(SessionRevocationController.class));
    }

    @Test
    void syncIsOffByDefaultWhateverTheAuthorizationSource() {
        for (String source : new String[] {"token", "shadow", "database"}) {
            runner.withPropertyValues("mercato.security.authorization-source=" + source)
                    .run(context -> assertThat(context)
                            .hasNotFailed()
                            .doesNotHaveBean(KeycloakSyncWorker.class)
                            .doesNotHaveBean(SessionRevocationController.class));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"token", "shadow"})
    void startFailsUnlessTheDatabaseDecidesWhoHasAccess(String source) {
        configured.withPropertyValues(
                "mercato.iam.sync.enabled=true", "mercato.security.authorization-source=" + source
        ).run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                .hasMessage("mercato.iam.sync.enabled requires mercato.security.authorization-source=database"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"buyer-client-secret", "staff-client-secret", "client-id"})
    void startFailsWithoutCredentials(String name) {
        configured.withPropertyValues("mercato.iam.sync.enabled=true", "mercato.iam.sync." + name + "=")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("mercato.iam.sync." + name));
    }

    @Test
    void aTypoFailsTheStart() {
        assertThat(catchThrowable(() -> configured.withPropertyValues("mercato.iam.sync.enabled=ture")
                .run(context -> assertThat(context).hasNotFailed()))).isNotNull();
    }

    @Test
    void secretsStayOutOfLogs() {
        configured.withPropertyValues("mercato.iam.sync.enabled=true")
                .run(context -> assertThat(context.getBean(KeycloakSyncProperties.class).toString())
                        .doesNotContain("test-only"));
    }
}
