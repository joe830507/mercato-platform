package io.github.joe830507.mercato.payment.internal.gateway;

import java.time.Instant;
import java.util.Objects;

public record SettlementRecord(
        Kind kind,
        String transactionId,
        String merchantReference,
        long amountMinor,
        String currency,
        Status status,
        Instant processedAt) {

    public SettlementRecord {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(transactionId, "transactionId");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(processedAt, "processedAt");
    }

    public enum Kind {
        PAYMENT,
        REFUND
    }

    public enum Status {
        SUCCEEDED,
        FAILED
    }
}
