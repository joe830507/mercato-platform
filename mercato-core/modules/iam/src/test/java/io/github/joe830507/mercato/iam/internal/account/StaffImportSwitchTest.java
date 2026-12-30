package io.github.joe830507.mercato.iam.internal.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;

import io.github.joe830507.mercato.iam.internal.security.IamSecurityProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** Only starts the context, so the import itself never runs. */
class StaffImportSwitchTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(IamSecurityProperties.class)
            .withBean(AccountRepository.class, () -> mock(AccountRepository.class))
            .withBean(AccountCreator.class, () -> mock(AccountCreator.class))
            .withUserConfiguration(StaffImportRunner.class);

    @ParameterizedTest
    @ValueSource(strings = {"true", "TRUE", "1", "yes", "on"})
    void everySpellingOfTrueEnablesTheImport(String value) {
        runner.withPropertyValues("mercato.iam.staff-import.enabled=" + value)
                .run(context -> assertThat(context).hasBean("staffImportRunner"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "0", "no", "off", ""})
    void everySpellingOfFalseDisablesIt(String value) {
        runner.withPropertyValues("mercato.iam.staff-import.enabled=" + value)
                .run(context -> assertThat(context).doesNotHaveBean("staffImportRunner"));
    }

    @Test
    void importIsOffByDefaultAndATypoFailsTheStart() {
        runner.run(context -> assertThat(context).doesNotHaveBean("staffImportRunner"));
        assertThat(catchThrowable(() -> runner
                .withPropertyValues("mercato.iam.staff-import.enabled=ture")
                .run(context -> assertThat(context).hasNotFailed()))).isNotNull();
    }
}
