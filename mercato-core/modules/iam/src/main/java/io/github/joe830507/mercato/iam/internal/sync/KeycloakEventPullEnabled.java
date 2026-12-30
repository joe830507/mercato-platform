package io.github.joe830507.mercato.iam.internal.sync;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Matches when {@code mercato.iam.event-pull.enabled} is true. Like {@link KeycloakSyncEnabled}, anything that is
 * not a boolean fails the start.
 */
class KeycloakEventPullEnabled implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return context.getEnvironment().getProperty("mercato.iam.event-pull.enabled", Boolean.class, false);
    }
}
