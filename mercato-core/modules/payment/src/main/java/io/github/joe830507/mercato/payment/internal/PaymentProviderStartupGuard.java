package io.github.joe830507.mercato.payment.internal;

import java.util.Arrays;
import java.util.Set;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.Ordered;
import org.springframework.core.PriorityOrdered;
import org.springframework.core.env.Environment;

/**
 * Fail-fast startup guard for {@code mercato.payment.provider} (docs/design/payment.md §10.3).
 *
 * Runs as a {@link BeanFactoryPostProcessor} with highest precedence so invalid provider values or enabling
 * {@code mock} outside {@code local}/{@code test} profiles aborts startup before any {@code DataSource} is
 * created and before any Flyway migration runs.
 */
public final class PaymentProviderStartupGuard
        implements BeanFactoryPostProcessor, EnvironmentAware, PriorityOrdered {

    public static final String PROVIDER_PROPERTY = "mercato.payment.provider";
    public static final String PROVIDER_NONE = "none";
    public static final String PROVIDER_MOCK = "mock";

    private static final Set<String> ALLOWED_PROVIDERS = Set.of(PROVIDER_NONE, PROVIDER_MOCK);
    private static final Set<String> ALLOWED_MOCK_PROFILES = Set.of("local", "test");

    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
        validate(environment);
    }

    static void validate(Environment env) {
        String provider = env.getProperty(PROVIDER_PROPERTY, PROVIDER_NONE);
        if (provider == null || !ALLOWED_PROVIDERS.contains(provider)) {
            throw new IllegalStateException(
                    "Invalid " + PROVIDER_PROPERTY + "='" + provider
                            + "': only 'none' and 'mock' are permitted in P0");
        }
        if (PROVIDER_MOCK.equals(provider)) {
            String[] activeProfiles = env.getActiveProfiles();
            if (activeProfiles.length == 0) {
                throw new IllegalStateException(
                        PROVIDER_PROPERTY + "=mock is forbidden when no Spring active profile is set; "
                                + "all active profiles must be in " + ALLOWED_MOCK_PROFILES);
            }
            for (String profile : activeProfiles) {
                if (!ALLOWED_MOCK_PROFILES.contains(profile)) {
                    throw new IllegalStateException(
                            PROVIDER_PROPERTY + "=mock is only allowed when all active profiles are in "
                                    + ALLOWED_MOCK_PROFILES + ", but active profiles were "
                                    + Arrays.toString(activeProfiles));
                }
            }
        }
    }
}
