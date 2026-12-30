package io.github.joe830507.mercato.iam.internal.web;

import io.github.joe830507.mercato.iam.internal.security.AuthorizationSource;
import io.github.joe830507.mercato.iam.internal.security.IamSecurityProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Stops the application from starting if the IAM admin API is on while tokens still decide: disabling an account
 * would then report success without blocking anyone.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnAdminApi
class AdminApiConfiguration {

    AdminApiConfiguration(IamSecurityProperties properties) {
        if (properties.getAuthorizationSource() != AuthorizationSource.DATABASE) {
            throw new IllegalStateException(
                    "mercato.iam.admin-api.enabled=true requires mercato.security.authorization-source=database");
        }
    }
}
