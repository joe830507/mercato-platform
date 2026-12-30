package io.github.joe830507.mercato.iam.internal.account;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Settings of the one-off command that creates the first {@code SUPER_ADMIN}. */
@ConfigurationProperties(prefix = "mercato.iam.bootstrap")
record BootstrapProperties(boolean enabled, String email) {

    /** Keeps the email out of logs. */
    @Override
    public String toString() {
        return "BootstrapProperties[enabled=" + enabled + "]";
    }
}
