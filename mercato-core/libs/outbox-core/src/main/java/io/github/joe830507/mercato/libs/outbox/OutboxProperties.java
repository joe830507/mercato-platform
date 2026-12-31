package io.github.joe830507.mercato.libs.outbox;

import java.time.Duration;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for transactional Outbox &amp; Inbox processing.
 */
@ConfigurationProperties(prefix = "mercato.outbox")
public class OutboxProperties {

    private static final Pattern VALID_SCHEMA_PATTERN = Pattern.compile("^[a-z][a-z0-9_]*$");

    private String schema = "mercato_outbox";
    private int maxAutoRetries = 5;
    private int batchSize = 50;
    private Duration initialBackoff = Duration.ofSeconds(1);
    private Duration maxBackoff = Duration.ofMinutes(5);
    private double backoffMultiplier = 2.0;
    private boolean relaySchedulingEnabled = false;
    private Duration pollInterval = Duration.ofMillis(500);
    private Duration leaseDuration = Duration.ofSeconds(30);
    private Duration idleRecheckDelay = Duration.ofMillis(200);
    private Duration reconcileInterval = Duration.ofMinutes(5);
    private Duration metricsSampleInterval = Duration.ofSeconds(5);

    public String getSchema() {
        return schema;
    }

    public void setSchema(String schema) {
        if (schema == null || !VALID_SCHEMA_PATTERN.matcher(schema).matches()) {
            throw new IllegalArgumentException(
                    "Invalid outbox schema name '" + schema + "' (must match " + VALID_SCHEMA_PATTERN.pattern() + ")"
            );
        }
        this.schema = schema;
    }

    public int getMaxAutoRetries() {
        return maxAutoRetries;
    }

    public void setMaxAutoRetries(int maxAutoRetries) {
        if (maxAutoRetries < 0) {
            throw new IllegalArgumentException("maxAutoRetries must be >= 0, got: " + maxAutoRetries);
        }
        this.maxAutoRetries = maxAutoRetries;
    }

    public int getBatchSize() {
        return batchSize;
    }

    public void setBatchSize(int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be >= 1, got: " + batchSize);
        }
        this.batchSize = batchSize;
    }

    public Duration getInitialBackoff() {
        return initialBackoff;
    }

    public void setInitialBackoff(Duration initialBackoff) {
        if (initialBackoff == null || initialBackoff.isNegative() || initialBackoff.isZero()) {
            throw new IllegalArgumentException("initialBackoff must be positive");
        }
        this.initialBackoff = initialBackoff;
    }

    public Duration getMaxBackoff() {
        return maxBackoff;
    }

    public void setMaxBackoff(Duration maxBackoff) {
        if (maxBackoff == null || maxBackoff.isNegative() || maxBackoff.isZero()) {
            throw new IllegalArgumentException("maxBackoff must be positive");
        }
        this.maxBackoff = maxBackoff;
    }

    public double getBackoffMultiplier() {
        return backoffMultiplier;
    }

    public void setBackoffMultiplier(double backoffMultiplier) {
        if (backoffMultiplier < 1.0) {
            throw new IllegalArgumentException("backoffMultiplier must be >= 1.0");
        }
        this.backoffMultiplier = backoffMultiplier;
    }

    public boolean isRelaySchedulingEnabled() {
        return relaySchedulingEnabled;
    }

    public void setRelaySchedulingEnabled(boolean relaySchedulingEnabled) {
        this.relaySchedulingEnabled = relaySchedulingEnabled;
    }

    public Duration getPollInterval() {
        return pollInterval;
    }

    public void setPollInterval(Duration pollInterval) {
        if (pollInterval == null || pollInterval.isNegative() || pollInterval.isZero()) {
            throw new IllegalArgumentException("pollInterval must be positive");
        }
        this.pollInterval = pollInterval;
    }

    public Duration getLeaseDuration() {
        return leaseDuration;
    }

    public void setLeaseDuration(Duration leaseDuration) {
        if (leaseDuration == null || leaseDuration.isNegative() || leaseDuration.isZero()) {
            throw new IllegalArgumentException("leaseDuration must be positive");
        }
        this.leaseDuration = leaseDuration;
    }

    public Duration getIdleRecheckDelay() {
        return idleRecheckDelay;
    }

    public void setIdleRecheckDelay(Duration idleRecheckDelay) {
        if (idleRecheckDelay == null || idleRecheckDelay.isNegative() || idleRecheckDelay.isZero()) {
            throw new IllegalArgumentException("idleRecheckDelay must be positive");
        }
        this.idleRecheckDelay = idleRecheckDelay;
    }

    public Duration getReconcileInterval() {
        return reconcileInterval;
    }

    public void setReconcileInterval(Duration reconcileInterval) {
        if (reconcileInterval == null || reconcileInterval.isNegative() || reconcileInterval.isZero()) {
            throw new IllegalArgumentException("reconcileInterval must be positive");
        }
        this.reconcileInterval = reconcileInterval;
    }

    public Duration getMetricsSampleInterval() {
        return metricsSampleInterval;
    }

    public void setMetricsSampleInterval(Duration metricsSampleInterval) {
        if (metricsSampleInterval == null || metricsSampleInterval.isNegative() || metricsSampleInterval.isZero()) {
            throw new IllegalArgumentException("metricsSampleInterval must be positive");
        }
        this.metricsSampleInterval = metricsSampleInterval;
    }
}
