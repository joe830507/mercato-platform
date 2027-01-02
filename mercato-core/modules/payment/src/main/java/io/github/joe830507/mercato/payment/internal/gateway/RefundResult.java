package io.github.joe830507.mercato.payment.internal.gateway;

import java.time.Instant;
import java.util.Objects;

public sealed interface RefundResult {

    record Succeeded(
            String providerRefundId,
            long amountMinor,
            String currency,
            Instant processedAt) implements RefundResult {

        public Succeeded {
            Objects.requireNonNull(providerRefundId, "providerRefundId");
            Objects.requireNonNull(currency, "currency");
            Objects.requireNonNull(processedAt, "processedAt");
        }
    }

    record Failed(RefundFailureCode code) implements RefundResult {

        public Failed {
            Objects.requireNonNull(code, "code");
        }
    }

    record Processing(String providerRefundId) implements RefundResult {

        public Processing {
            Objects.requireNonNull(providerRefundId, "providerRefundId");
        }
    }

    record NotFound() implements RefundResult {
    }

    record Indeterminate(IndeterminateReason reason) implements RefundResult {

        public Indeterminate {
            Objects.requireNonNull(reason, "reason");
        }
    }
}
