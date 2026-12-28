package io.github.joe830507.mercato.iam.api;

/**
 * Isolated Keycloak realms enforced by Mercato IAM.
 */
public enum ActorRealm {
    BUYER("mercato-buyer"),
    STAFF("mercato-staff");

    private final String realmName;

    ActorRealm(String realmName) {
        this.realmName = realmName;
    }

    public String realmName() {
        return realmName;
    }
}
