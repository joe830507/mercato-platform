package io.github.joe830507.mercato.iam.internal.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for dual-realm Keycloak JWT validation.
 *
 * <p>Access token TTL is 5 minutes (300s) in Keycloak realm config; user disablement or role
 * revocation takes effect at most at access token expiry.
 */
@ConfigurationProperties(prefix = "mercato.security")
public class IamSecurityProperties {

    private static final String TOKEN_AUTHORIZATION_SOURCE = "token";

    private RealmProperties buyer = new RealmProperties("http://localhost:8180/realms/mercato-buyer", "mercato-buyer");
    private RealmProperties staff = new RealmProperties("http://localhost:8180/realms/mercato-staff", "mercato-staff");
    private String authorizationSource = TOKEN_AUTHORIZATION_SOURCE;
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

    public String getAuthorizationSource() {
        return authorizationSource;
    }

    /**
     * Rejects every value but {@code token}, which stops the application from starting. {@code shadow} and
     * {@code database} belong to later transition steps and must not silently fall back to the token.
     */
    public void setAuthorizationSource(String authorizationSource) {
        if (!TOKEN_AUTHORIZATION_SOURCE.equals(authorizationSource)) {
            throw new IllegalArgumentException(
                    "mercato.security.authorization-source supports only 'token', but was '" + authorizationSource + "'"
            );
        }
        this.authorizationSource = authorizationSource;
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
