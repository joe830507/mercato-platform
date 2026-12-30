package io.github.joe830507.mercato.iam.api;

/**
 * Token roles scoped strictly to their respective Keycloak realms, each with the database role it stands for.
 */
public enum MercatoRole {
    BUYER("BUYER", "BUYER"),
    ADMIN("ADMIN", "SUPER_ADMIN"),
    OPERATOR("OPERATOR", "OPS_ADMIN");

    private final String roleName;
    private final String roleCode;

    MercatoRole(String roleName, String roleCode) {
        this.roleName = roleName;
        this.roleCode = roleCode;
    }

    public String roleName() {
        return roleName;
    }

    /**
     * The {@code role_code} in {@code mercato_iam.roles}.
     */
    public String roleCode() {
        return roleCode;
    }
}
