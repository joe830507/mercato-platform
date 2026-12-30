package io.github.joe830507.mercato.iam.internal.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for dual-realm Keycloak JWT validation.
 *
 * <p>Access tokens live 270 seconds, accepted for 30 more to allow for clock skew. Disabling an account or
 * withdrawing a role takes effect on the next request when the authorization source is {@code database},
 * otherwise once the token expires.
 */
@ConfigurationProperties(prefix = "mercato.security")
public class IamSecurityProperties {

    private RealmProperties buyer = new RealmProperties("http://localhost:8180/realms/mercato-buyer", "mercato-buyer");
    private RealmProperties staff = new RealmProperties("http://localhost:8180/realms/mercato-staff", "mercato-staff");
    private AuthorizationSource authorizationSource = AuthorizationSource.TOKEN;
    private String roleClaimPath = "realm_access.roles";

    public RealmProperties getBuyer() {
        return buyer;
    }

    public void setBuyer(RealmProperties buyer) {
        this.buyer = buyer;
    }

    public RealmProperties getStaff() {
        return staff;
    }

    public void setStaff(RealmProperties staff) {
        this.staff = staff;
    }

    public AuthorizationSource getAuthorizationSource() {
        return authorizationSource;
    }

    /**
     * Accepts {@code token}, {@code shadow} and {@code database}, spelled exactly like that. Any other value
     * stops the application from starting, so a typo never silently selects another source.
     */
    public void setAuthorizationSource(String authorizationSource) {
        this.authorizationSource = AuthorizationSource.of(authorizationSource);
    }

    public String getRoleClaimPath() {
        return roleClaimPath;
    }

    public void setRoleClaimPath(String roleClaimPath) {
        this.roleClaimPath = roleClaimPath;
    }

    public static class RealmProperties {

        private String issuerUri;
        private String jwkSetUri;
        private String expectedAudience;

        public RealmProperties() {
        }

        public RealmProperties(String issuerUri, String expectedAudience) {
            this.issuerUri = issuerUri;
            this.expectedAudience = expectedAudience;
        }

        public String getIssuerUri() {
            return issuerUri;
        }

        public void setIssuerUri(String issuerUri) {
            this.issuerUri = issuerUri;
        }

        public String getJwkSetUri() {
            return jwkSetUri;
        }

        public void setJwkSetUri(String jwkSetUri) {
            this.jwkSetUri = jwkSetUri;
        }

        public String getExpectedAudience() {
            return expectedAudience;
        }

        public void setExpectedAudience(String expectedAudience) {
            this.expectedAudience = expectedAudience;
        }

        public String resolveJwkSetUri() {
            if (jwkSetUri != null && !jwkSetUri.isBlank()) {
                return jwkSetUri;
            }
            if (issuerUri == null || issuerUri.isBlank()) {
                throw new IllegalStateException("issuerUri must be configured for Keycloak realm");
            }
            String base = issuerUri.endsWith("/") ? issuerUri.substring(0, issuerUri.length() - 1) : issuerUri;
            return base + "/protocol/openid-connect/certs";
        }
    }
}
