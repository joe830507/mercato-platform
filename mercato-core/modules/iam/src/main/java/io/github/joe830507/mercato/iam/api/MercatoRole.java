package io.github.joe830507.mercato.iam.api;

/**
 * Application roles scoped strictly to their respective Keycloak realms.
 */
public enum MercatoRole {
    BUYER("BUYER"),
    ADMIN("ADMIN"),
    OPERATOR("OPERATOR");

    private final String roleName;

    MercatoRole(String roleName) {
        this.roleName = roleName;
    }

    public String roleName() {
        return roleName;
    }

    public String authority() {
        return "ROLE_" + roleName;
    }
}
