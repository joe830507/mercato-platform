package io.github.joe830507.mercato.iam.internal.web;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** For controllers of the IAM admin API, which only exist with {@code mercato.iam.admin-api.enabled=true}. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Conditional(ConditionalOnAdminApi.Enabled.class)
@interface ConditionalOnAdminApi {

    /** Accepts every spelling Spring converts to a boolean. Anything else fails the start. */
    class Enabled implements Condition {

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return context.getEnvironment().getProperty("mercato.iam.admin-api.enabled", Boolean.class, false);
        }
    }
}
