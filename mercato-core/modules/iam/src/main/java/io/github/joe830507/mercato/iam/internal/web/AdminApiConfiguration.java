package io.github.joe830507.mercato.iam.internal.web;

import io.github.joe830507.mercato.iam.internal.security.AuthorizationSource;
import io.github.joe830507.mercato.iam.internal.security.IamSecurityProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Stops the application from starting if the IAM admin API is on while tokens still decide: disabling an account
 * would then report success without blocking anyone.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnAdminApi
class AdminApiConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AdminApiConfiguration.class);

    AdminApiConfiguration(IamSecurityProperties properties, Environment environment) {
        if (properties.getAuthorizationSource() != AuthorizationSource.DATABASE) {
            throw new IllegalStateException(
                    "mercato.iam.admin-api.enabled=true requires mercato.security.authorization-source=database");
        }
        if (!environment.getProperty("mercato.iam.sync.enabled", Boolean.class, false)) {
            log.warn("The IAM admin API is on but mercato.iam.sync.enabled is off: disabled and suspended accounts are "
                    + "not synced to Keycloak, new staff get no setup email, lockouts are not lifted, and there is no backlog metric to alert on");
        }
    }
}
