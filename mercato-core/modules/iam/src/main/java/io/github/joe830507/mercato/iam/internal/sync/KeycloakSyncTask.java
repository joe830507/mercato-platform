package io.github.joe830507.mercato.iam.internal.sync;

/**
 * A claimed row of {@code keycloak_sync_tasks}.
 *
 * @param version      the {@code requested_version} at the time of the claim
 * @param attemptCount failures in a row before this attempt
 * @param leaseOwner   different for every claim
 */
record KeycloakSyncTask(
        String accountId,
        long version,
        boolean logoutRequested,
        boolean unlockRequested,
        boolean setupEmailRequested,
        int attemptCount,
        String leaseOwner
) {
}
