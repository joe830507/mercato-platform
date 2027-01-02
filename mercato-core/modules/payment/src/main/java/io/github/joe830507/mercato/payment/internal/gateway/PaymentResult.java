package io.github.joe830507.mercato.payment.internal.gateway;

import java.time.Instant;
import java.util.Objects;

public sealed interface PaymentResult {

    record Succeeded(
            String transactionId,
            long amountMinor,
            String currency,
            Instant processedAt,
            CardSummary card) implements PaymentResult {

        public Succeeded {
            Objects.requireNonNull(transactionId, "transactionId");
            Objects.requireNonNull(currency, "currency");
            Objects.requireNonNull(processedAt, "processedAt");
        }
    }

    record Failed(PaymentFailureCode code, String transactionId) implements PaymentResult {

        public Failed {
            Objects.requireNonNull(code, "code");
        }
    }

    record Processing(String transactionId) implements PaymentResult {

        public Processing {
            Objects.requireNonNull(transactionId, "transactionId");
        }
    }

    /** Only from a query. From {@code charge} it is treated as {@link Indeterminate}. */
    record NotFound() implements PaymentResult {
    }

    record Indeterminate(IndeterminateReason reason) implements PaymentResult {

        public Indeterminate {
            Objects.requireNonNull(reason, "reason");
        }
    }
}
