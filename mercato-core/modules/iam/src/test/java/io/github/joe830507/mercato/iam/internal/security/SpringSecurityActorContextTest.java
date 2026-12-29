package io.github.joe830507.mercato.iam.internal.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.api.MercatoRole;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class SpringSecurityActorContextTest {

    private final SpringSecurityActorContext actorContext = new SpringSecurityActorContext();

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void requirePermissionReturnsTheActorThatHoldsIt() {
        AuthenticatedActor actor = signIn("order:ship");

        assertThat(actorContext.requirePermission("order:ship")).isEqualTo(actor);
    }

    @Test
    void requirePermissionDeniesMissingPermissionAndAnonymousCallers() {
        assertThatThrownBy(() -> actorContext.requirePermission("order:ship"))
                .isInstanceOf(AccessDeniedException.class);

        signIn("order:read");
        assertThatThrownBy(() -> actorContext.requirePermission("order:ship"))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void platformPermissionDoesNotSatisfyASellerScopedCheck() {
        signIn("catalog:product:write");

        assertThatThrownBy(() -> actorContext.requirePermission("catalog:product:write", "seller-1"))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void blankArgumentsAreProgrammingErrors() {
        signIn("order:ship");

        assertThatThrownBy(() -> actorContext.requirePermission(" ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> actorContext.requirePermission("order:ship", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static AuthenticatedActor signIn(String... permissions) {
        AuthenticatedActor actor = new AuthenticatedActor(
                "account-1", ActorRealm.STAFF, Set.of(MercatoRole.OPERATOR), Set.of(permissions), "corr-1", null
        );
        TestingAuthenticationToken authentication = new TestingAuthenticationToken("account-1", null, permissions);
        authentication.setDetails(actor);
        authentication.setAuthenticated(true);
        SecurityContextHolder.getContext().setAuthentication(authentication);
        return actor;
    }
}
