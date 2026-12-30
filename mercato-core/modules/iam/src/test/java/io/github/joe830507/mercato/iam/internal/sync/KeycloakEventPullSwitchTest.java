package io.github.joe830507.mercato.iam.internal.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;

import io.github.joe830507.mercato.iam.internal.security.IamSecurityProperties;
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

/** Only starts the context without {@code ApplicationReadyEvent}, so nothing is pulled. */
class KeycloakEventPullSwitchTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(IamSecurityProperties.class)
    static class SecurityProperties {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(KeycloakEventCursorRepository.class, () -> mock(KeycloakEventCursorRepository.class))
            .withBean(KeycloakEventRecorder.class, () -> mock(KeycloakEventRecorder.class))
            .withBean(ObjectMapper.class, () -> JsonMapper.builder().build())
            .withBean(Clock.class, Clock::systemUTC)
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withUserConfiguration(SecurityProperties.class, KeycloakEventPullConfiguration.class);

    private final ApplicationContextRunner enabled = runner.withPropertyValues(
            "mercato.iam.event-pull.enabled=true",
            "mercato.iam.event-pull.buyer-client-secret=test-only",
            "mercato.iam.event-pull.staff-client-secret=test-only",
            "mercato.iam.sync.client-id=sync",
            "mercato.iam.sync.buyer-client-secret=test-only",
            "mercato.iam.sync.staff-client-secret=test-only");

    @Test
    void isOffByDefault() {
        runner.run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(KeycloakEventPuller.class));
    }

    @Test
    void startsWhateverTheAuthorizationSourceAndKeepsSecretsOutOfLogs() {
        for (String source : new String[] {"token", "shadow", "database"}) {
            enabled.withPropertyValues("mercato.security.authorization-source=" + source).run(context -> {
                assertThat(context).hasSingleBean(KeycloakEventPuller.class);
                assertThat(context.getBean(KeycloakEventPullProperties.class).toString()).doesNotContain("test-only");
            });
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"event-pull.client-id", "event-pull.buyer-client-secret", "event-pull.staff-client-secret",
            "sync.buyer-client-secret", "sync.staff-client-secret"})
    void startFailsWithoutCredentials(String name) {
        enabled.withPropertyValues("mercato.iam." + name + "=")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("mercato.iam." + name));
    }

    @Test
    void aTypoFailsTheStart() {
        assertThat(catchThrowable(() -> enabled.withPropertyValues("mercato.iam.event-pull.enabled=ture")
                .run(context -> assertThat(context).hasNotFailed()))).isNotNull();
    }
}
