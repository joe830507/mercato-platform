package io.github.joe830507.mercato.payment.internal;

import java.time.Duration;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuration properties for the payment module (docs/design/payment.md §10.5).
 *
 * Validation runs after Spring Boot property binding via {@link #validate()} so invalid configuration
 * never triggers a {@code BindException} that could echo raw webhook secret values in failure reports.
 */
@ConfigurationProperties(prefix = "mercato.payment")
public record PaymentProperties(
        @DefaultValue("none") String provider,
        @DefaultValue Charge charge,
        @DefaultValue Gateway gateway,
        @DefaultValue Query query,
        @DefaultValue Refund refund,
        Map<String, WebhookProvider> webhook,
        @DefaultValue Reconciliation reconciliation) {

    public static final Duration MAX_GATEWAY_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration SHORT_TRANSACTION_TIMEOUT = Duration.ofSeconds(10);

    private static final List<Duration> DEFAULT_RETRY_DELAYS = List.of(
            Duration.ofMinutes(1),
            Duration.ofMinutes(5),
            Duration.ofMinutes(30),
            Duration.ofHours(2),
            Duration.ofHours(6));

    public PaymentProperties {
        provider = provider == null ? PaymentProviderStartupGuard.PROVIDER_NONE : provider;
        charge = charge == null ? new Charge(50) : charge;
        gateway = gateway == null ? new Gateway(Duration.ofSeconds(2), Duration.ofSeconds(10)) : gateway;
        query = query == null ? new Query(Duration.ofHours(24)) : query;
        refund = refund == null ? new Refund(DEFAULT_RETRY_DELAYS, Duration.ofMinutes(2), Duration.ofHours(24)) : refund;
        webhook = webhook == null ? Map.of() : Map.copyOf(webhook);
        reconciliation = reconciliation == null ? new Reconciliation(LocalTime.of(3, 0), 7, 90) : reconciliation;
    }

    /** Validates all bounds and webhook secret constraints after binding without including any secret values. */
    public void validate() {
        if (charge.maxConcurrent() < 1) {
            throw new IllegalStateException(
                    "mercato.payment.charge.max-concurrent must be at least 1, got " + charge.maxConcurrent());
        }
        if (gateway.connectTimeout() == null || gateway.connectTimeout().isZero() || gateway.connectTimeout().isNegative()) {
            throw new IllegalStateException(
                    "mercato.payment.gateway.connect-timeout must be positive, got " + gateway.connectTimeout());
        }
        if (gateway.timeout() == null || gateway.timeout().isZero() || gateway.timeout().isNegative()) {
            throw new IllegalStateException(
                    "mercato.payment.gateway.timeout must be positive, got " + gateway.timeout());
        }
        if (gateway.timeout().compareTo(MAX_GATEWAY_TIMEOUT) > 0) {
            throw new IllegalStateException(
                    "mercato.payment.gateway.timeout (" + gateway.timeout()
                            + ") must not exceed " + MAX_GATEWAY_TIMEOUT);
        }
        if (gateway.connectTimeout().compareTo(gateway.timeout()) > 0) {
            throw new IllegalStateException(
                    "mercato.payment.gateway.connect-timeout (" + gateway.connectTimeout()
                            + ") must not exceed mercato.payment.gateway.timeout (" + gateway.timeout() + ")");
        }
        if (query.window() == null || query.window().isZero() || query.window().isNegative()) {
            throw new IllegalStateException(
                    "mercato.payment.query.window must be positive, got " + query.window());
        }
        for (Duration delay : refund.retryDelays()) {
            if (delay == null || delay.isZero() || delay.isNegative()) {
                throw new IllegalStateException(
                        "mercato.payment.refund.retry-delays must contain only positive durations");
            }
        }
        if (refund.lease() == null || refund.lease().isZero() || refund.lease().isNegative()) {
            throw new IllegalStateException(
                    "mercato.payment.refund.lease must be positive, got " + refund.lease());
        }
        Duration minimumLease = gateway.timeout().multipliedBy(2)
                .plus(SHORT_TRANSACTION_TIMEOUT.multipliedBy(2));
        if (refund.lease().compareTo(minimumLease) < 0) {
            throw new IllegalStateException(
                    "mercato.payment.refund.lease (" + refund.lease()
                            + ") must be at least 2 * gateway.timeout + 2 * short transaction timeout ("
                            + minimumLease + ")");
        }
        if (refund.pendingMax() == null || refund.pendingMax().isZero() || refund.pendingMax().isNegative()) {
            throw new IllegalStateException(
                    "mercato.payment.refund.pending-max must be positive, got " + refund.pendingMax());
        }
        for (Map.Entry<String, WebhookProvider> entry : webhook.entrySet()) {
            String providerName = entry.getKey();
            WebhookProvider wp = entry.getValue();
            List<String> secrets = wp == null ? List.of() : wp.secrets();
            if (secrets.size() > 2) {
                throw new IllegalStateException(
                        "mercato.payment.webhook." + providerName
                                + ".secrets supports at most 2 secrets, got " + secrets.size());
            }
            for (String secret : secrets) {
                if (secret == null || secret.isBlank()) {
                    throw new IllegalStateException(
                            "mercato.payment.webhook." + providerName
                                    + ".secrets must not contain blank values (configured count="
                                    + secrets.size() + ")");
                }
            }
        }
        if (reconciliation.runAfter() == null) {
            throw new IllegalStateException("mercato.payment.reconciliation.run-after must not be null");
        }
        if (reconciliation.catchUpDays() < 1) {
            throw new IllegalStateException(
                    "mercato.payment.reconciliation.catch-up-days must be at least 1, got "
                            + reconciliation.catchUpDays());
        }
        if (reconciliation.manualMaxAgeDays() < 1) {
            throw new IllegalStateException(
                    "mercato.payment.reconciliation.manual-max-age-days must be at least 1, got "
                            + reconciliation.manualMaxAgeDays());
        }
    }

    public record Charge(@DefaultValue("50") int maxConcurrent) {
    }

    public record Gateway(
            @DefaultValue("2s") Duration connectTimeout,
            @DefaultValue("10s") Duration timeout) {
    }

    public record Query(@DefaultValue("24h") Duration window) {
    }

    public record Refund(
            List<Duration> retryDelays,
            @DefaultValue("2m") Duration lease,
            @DefaultValue("24h") Duration pendingMax) {
        public Refund {
            retryDelays = (retryDelays == null || retryDelays.isEmpty())
                    ? DEFAULT_RETRY_DELAYS
                    : List.copyOf(retryDelays);
        }
    }

    public record WebhookProvider(List<String> secrets) {
        public WebhookProvider {
            secrets = secrets == null ? List.of() : List.copyOf(secrets);
        }

        @Override
        public String toString() {
            return "WebhookProvider[secretsCount=" + secrets.size() + "]";
        }
    }

    public record Reconciliation(
            @DefaultValue("03:00") LocalTime runAfter,
            @DefaultValue("7") int catchUpDays,
            @DefaultValue("90") int manualMaxAgeDays) {
    }
}
