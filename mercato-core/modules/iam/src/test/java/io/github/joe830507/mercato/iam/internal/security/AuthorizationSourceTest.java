package io.github.joe830507.mercato.iam.internal.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class AuthorizationSourceTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesConfiguration.class);

    @Test
    void tokenIsTheDefault() {
        runner.run(context -> assertThat(context.getBean(IamSecurityProperties.class).getAuthorizationSource())
                .isEqualTo(AuthorizationSource.TOKEN));
    }

    @ParameterizedTest
    @CsvSource({"token, TOKEN", "shadow, SHADOW", "database, DATABASE"})
    void everySourceCanBeSelected(String value, AuthorizationSource expected) {
        runner.withPropertyValues("mercato.security.authorization-source=" + value)
                .run(context -> assertThat(context.getBean(IamSecurityProperties.class).getAuthorizationSource())
                        .isEqualTo(expected));
    }

    @ParameterizedTest
    @ValueSource(strings = {"TOKEN", "Database", "shadow-mode", "unknown", ""})
    void anyOtherValueStopsTheApplicationFromStarting(String value) {
        runner.withPropertyValues("mercato.security.authorization-source=" + value)
                .run(context -> assertThat(context).getFailure()
                        .hasStackTraceContaining("mercato.security.authorization-source must be 'token', 'shadow' or 'database'"));
    }

    @EnableConfigurationProperties(IamSecurityProperties.class)
    static class PropertiesConfiguration {
    }
}
