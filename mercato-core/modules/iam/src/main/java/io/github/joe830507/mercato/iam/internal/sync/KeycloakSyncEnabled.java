package io.github.joe830507.mercato.iam.internal.sync;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Matches when {@code mercato.iam.sync.enabled} is true, in any spelling Spring converts to a boolean. Anything
 * that is not a boolean fails the start, so a typo never leaves the sync silently off.
 */
public class KeycloakSyncEnabled implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return context.getEnvironment().getProperty("mercato.iam.sync.enabled", Boolean.class, false);
    }
}
