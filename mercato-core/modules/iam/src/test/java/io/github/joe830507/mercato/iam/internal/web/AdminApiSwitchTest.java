package io.github.joe830507.mercato.iam.internal.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;

import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.internal.account.AccountAdminService;
import io.github.joe830507.mercato.iam.internal.account.StaffAccountService;
import io.github.joe830507.mercato.iam.internal.security.IamSecurityProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;

@ExtendWith(OutputCaptureExtension.class)
class AdminApiSwitchTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(IamSecurityProperties.class)
    static class Properties {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(AccountAdminService.class, () -> mock(AccountAdminService.class))
            .withBean(StaffAccountService.class, () -> mock(StaffAccountService.class))
            .withBean(ActorContext.class, () -> mock(ActorContext.class))
            .withUserConfiguration(Properties.class, AdminApiConfiguration.class, AdminAccountController.class,
                    StaffAccountController.class);

    @Test
    void adminApiIsOffByDefaultWhateverTheAuthorizationSource() {
        runner.run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(AdminAccountController.class)
                        .doesNotHaveBean(StaffAccountController.class));
        runner.withPropertyValues("mercato.security.authorization-source=database")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(AdminAccountController.class)
                        .doesNotHaveBean(StaffAccountController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "TRUE", "1", "yes", "on"})
    void itStartsWithTheDatabaseSource(String enabled) {
        runner.withPropertyValues(
                        "mercato.iam.admin-api.enabled=" + enabled, "mercato.security.authorization-source=database")
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(AdminAccountController.class)
                        .hasSingleBean(StaffAccountController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"token", "shadow"})
    void anyOtherSourceFailsTheStart(String source) {
        runner.withPropertyValues(
                        "mercato.iam.admin-api.enabled=true", "mercato.security.authorization-source=" + source)
                .run(context -> assertThat(context).getFailure()
                        .hasStackTraceContaining("requires mercato.security.authorization-source=database"));
        runner.withPropertyValues("mercato.iam.admin-api.enabled=true")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void aTypoFailsTheStart() {
        assertThat(catchThrowable(() -> runner
                .withPropertyValues(
                        "mercato.iam.admin-api.enabled=ture", "mercato.security.authorization-source=database")
                .run(context -> assertThat(context).hasNotFailed()))).isNotNull();
    }

    @Test
    void startWarnsWhileNothingSyncsAccountsToKeycloak(CapturedOutput output) {
        ApplicationContextRunner enabled = runner.withPropertyValues(
                "mercato.iam.admin-api.enabled=true", "mercato.security.authorization-source=database");

        enabled.withPropertyValues("mercato.iam.sync.enabled=true")
                .run(context -> assertThat(context).hasNotFailed());
        assertThat(output).doesNotContain("mercato.iam.sync.enabled is off");

        enabled.run(context -> assertThat(context).hasNotFailed());
        assertThat(output).containsPattern("WARN.*mercato.iam.sync.enabled is off");
    }
}
