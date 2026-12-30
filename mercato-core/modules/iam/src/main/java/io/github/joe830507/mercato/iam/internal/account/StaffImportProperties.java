package io.github.joe830507.mercato.iam.internal.account;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings of the one-off staff import. The client needs {@code manage-users} in the staff realm.
 */
@ConfigurationProperties(prefix = "mercato.iam.staff-import")
record StaffImportProperties(boolean enabled, String clientId, String clientSecret) {

    /** Keeps the secret out of logs. */
    @Override
    public String toString() {
        return "StaffImportProperties[enabled=" + enabled + ", clientId=" + clientId + "]";
    }
}
