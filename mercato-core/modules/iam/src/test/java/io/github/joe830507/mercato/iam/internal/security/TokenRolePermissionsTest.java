package io.github.joe830507.mercato.iam.internal.security;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;

class TokenRolePermissionsTest {

    private static final Set<String> BUYER = Set.of(
            "iam:self:read", "iam:self:revoke_sessions",
            "cart:own:manage", "checkout:own:create", "order:own:read", "order:own:cancel",
            "order:own:confirm_receipt", "payment:own:create", "payment:own:read"
    );
    private static final Set<String> OPERATOR = Set.of(
            "iam:self:read", "iam:self:revoke_sessions",
            "outbox:event:read",
            "catalog:product:read", "catalog:product:write", "catalog:product:publish", "catalog:category:write",
            "inventory:stock:read", "inventory:stock:adjust",
            "order:read", "order:ship", "order:cancel",
            "payment:refund:read", "payment:refund:retry", "payment:reconciliation:read",
            "payment:reconciliation:run", "payment:reconciliation:resolve"
    );
    private static final Set<String> ADMIN = Set.of(
            "iam:self:read", "iam:self:revoke_sessions",
            "iam:account:read", "iam:account:create", "iam:account:disable", "iam:account:suspend",
            "iam:account:unlock", "iam:role:read", "iam:role:manage",
            "audit:log:read", "outbox:event:read", "outbox:event:replay", "payment:refund:manual_settle",
            "catalog:product:read", "catalog:product:write", "catalog:product:publish", "catalog:category:write",
            "inventory:stock:read", "inventory:stock:adjust",
            "order:read", "order:ship", "order:cancel",
            "payment:refund:read", "payment:refund:retry", "payment:reconciliation:read",
            "payment:reconciliation:run", "payment:reconciliation:resolve"
    );

    private final IamSecurityProperties properties = new IamSecurityProperties();
    private final MercatoJwtAuthenticationConverter converter = new MercatoJwtAuthenticationConverter(properties);

    @Test
    void eachTokenRoleGrantsThePermissionsOfItsNewRole() {
        assertGranted(buyer("BUYER"), BUYER);
        assertGranted(staff("OPERATOR"), OPERATOR);
        assertGranted(staff("ADMIN"), ADMIN);
        assertGranted(staff("ADMIN", "OPERATOR"), ADMIN);
    }

    @Test
    void rolesOfTheOtherRealmAndUnknownRolesGrantNothing() {
        assertGranted(buyer("ADMIN", "OPERATOR"), Set.of());
        assertGranted(buyer("BUYER", "ADMIN"), BUYER);
        assertGranted(staff("BUYER"), Set.of());
        assertGranted(staff("OPERATOR", "BUYER"), OPERATOR);
        assertGranted(staff("SUPER_ADMIN", "OPS_ADMIN", "iam:role:manage"), Set.of());
        assertGranted(staff(), Set.of());
    }

    /** Authorities are exactly the permissions, so a leftover {@code hasRole} check denies instead of passing. */
    private void assertGranted(Jwt jwt, Set<String> expected) {
        Authentication authentication = converter.convert(jwt);
        assertThat(authentication.getAuthorities())
                .extracting(GrantedAuthority::getAuthority)
                .containsExactlyInAnyOrderElementsOf(expected);
        AuthenticatedActor actor = (AuthenticatedActor) authentication.getDetails();
        assertThat(actor.permissions()).isEqualTo(expected);
        assertThat(actor.accountId()).isEqualTo("account-1");
    }

    private Jwt buyer(String... roles) {
        return jwt(properties.getBuyer().getIssuerUri(), roles);
    }

    private Jwt staff(String... roles) {
        return jwt(properties.getStaff().getIssuerUri(), roles);
    }

    private static Jwt jwt(String issuer, String... roles) {
        return Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .issuer(issuer)
                .subject("account-1")
                .claim("realm_access", Map.of("roles", List.of(roles)))
                .build();
    }
}
