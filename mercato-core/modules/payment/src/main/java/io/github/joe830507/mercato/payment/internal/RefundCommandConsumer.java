package io.github.joe830507.mercato.payment.internal;

import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import io.github.joe830507.mercato.libs.observability.CorrelationId;
import io.github.joe830507.mercato.libs.outbox.EventConsumer;
import io.github.joe830507.mercato.libs.outbox.InProcessEventPublisher;
import io.github.joe830507.mercato.libs.outbox.InboxGuard;
import io.github.joe830507.mercato.libs.outbox.NonRetryableEventException;
import io.github.joe830507.mercato.libs.outbox.OutboxEvent;
import io.github.joe830507.mercato.payment.internal.RefundEventContracts.RefundReasonCode;
import io.github.joe830507.mercato.payment.internal.RefundEventContracts.RefundRequestCommand;
import jakarta.annotation.PostConstruct;
import java.util.Objects;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Consumes refund commands from {@link EventTopics#PAYMENT_COMMANDS_V1} under consumer group
 * {@code payment} (docs/design/payment.md §6.1, §9, §12.1).
 *
 * <p>Sets bounded DB waits BEFORE entering {@link InboxGuard}, locks the payment row, verifies the
 * snapshot, and inserts a {@code PENDING} refund. Never invokes {@code PaymentGateway}.
 */
@Component
class RefundCommandConsumer implements EventConsumer {

    static final String CONSUMER_GROUP = "payment";

    private static final Pattern CURRENCY_PATTERN = Pattern.compile("^[A-Z]{3}$");
    private static final TypeReference<EventEnvelope<RefundRequestCommand>> COMMAND_ENVELOPE =
            new TypeReference<>() { };

    private final InProcessEventPublisher publisher;
    private final InboxGuard inbox;
    private final RefundRepository repository;
    private final RefundStateService refundStateService;
    private final ObjectMapper objectMapper;

    RefundCommandConsumer(
            InProcessEventPublisher publisher,
            InboxGuard inbox,
            RefundRepository repository,
            RefundStateService refundStateService,
            ObjectMapper objectMapper) {
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.inbox = Objects.requireNonNull(inbox, "inbox");
        this.repository = Objects.requireNonNull(repository, "repository");
        this.refundStateService = Objects.requireNonNull(refundStateService, "refundStateService");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    @PostConstruct
    void subscribe() {
        publisher.subscribe(EventTopics.PAYMENT_COMMANDS_V1, this);
    }

    @Override
    public void accept(OutboxEvent event) {
        try (MDC.MDCCloseable ignored = MDC.putCloseable(CorrelationId.MDC_KEY, event.correlationId())) {
            // Bound lock/statement/transaction waits BEFORE InboxGuard (docs/design/payment.md §6.1, §9).
            repository.limitWaits();
            inbox.executeOnce(CONSUMER_GROUP, event, () -> handle(event));
        }
    }

    private void handle(OutboxEvent event) {
        if (!RefundEventContracts.REQUEST_REFUND_EVENT_TYPE.equals(event.eventType())) {
            throw unprocessable(event, "unsupported eventType " + event.eventType(), null);
        }
        if (event.schemaVersion() != RefundEventContracts.SCHEMA_VERSION) {
            throw unprocessable(event, "unsupported schemaVersion " + event.schemaVersion(), null);
        }
        if (!RefundEventContracts.PAYMENT_AGGREGATE_TYPE.equals(event.aggregateType())) {
            throw unprocessable(event, "unexpected aggregateType " + event.aggregateType(), null);
        }
        if (event.aggregateVersion() != RefundEventContracts.AGGREGATE_VERSION) {
            throw unprocessable(event, "unexpected aggregateVersion " + event.aggregateVersion(), null);
        }

        EventEnvelope<RefundRequestCommand> envelope = parseEnvelope(event);
        RefundRequestCommand data = envelope.data();
        validateCommandData(event, envelope, data);

        RefundReasonCode reasonCode = RefundReasonCode.fromCode(data.reasonCode())
                .orElseThrow(() -> unprocessable(event, "invalid reasonCode " + data.reasonCode(), null));

        refundStateService.createPendingRefundFromCommand(
                data.paymentId(),
                data.checkoutId(),
                data.orderId(),
                data.amountMinor(),
                data.currency(),
                reasonCode);
    }

    private EventEnvelope<RefundRequestCommand> parseEnvelope(OutboxEvent event) {
        EventEnvelope<RefundRequestCommand> envelope;
        try {
            envelope = objectMapper.readValue(event.payload(), COMMAND_ENVELOPE);
        } catch (JacksonException | IllegalArgumentException ex) {
            throw unprocessable(event, "malformed payload", ex);
        }
        if (envelope == null || envelope.data() == null) {
            throw unprocessable(event, "malformed payload: missing envelope or data", null);
        }
        return envelope;
    }

    private static void validateCommandData(
            OutboxEvent event,
            EventEnvelope<RefundRequestCommand> envelope,
            RefundRequestCommand data) {
        if (isBlankOrTooLong(data.checkoutId(), 64)
                || isBlankOrTooLong(data.orderId(), 64)
                || isBlankOrTooLong(data.paymentId(), 64)) {
            throw unprocessable(event, "missing or invalid identifier in data", null);
        }
        if (data.amountMinor() == null || data.amountMinor() < 1L) {
            throw unprocessable(event, "amountMinor must be >= 1", null);
        }
        if (data.currency() == null || !CURRENCY_PATTERN.matcher(data.currency()).matches()) {
            throw unprocessable(event, "invalid currency", null);
        }
        if (!data.paymentId().equals(event.aggregateId())) {
            throw unprocessable(event, "aggregateId does not match data.paymentId", null);
        }
        if (!data.checkoutId().equals(event.partitionKey())) {
            throw unprocessable(event, "partitionKey does not match data.checkoutId", null);
        }
        if (envelope.checkoutId() == null || !data.checkoutId().equals(envelope.checkoutId())) {
            throw unprocessable(event, "envelope checkoutId does not match data.checkoutId", null);
        }
    }

    private static boolean isBlankOrTooLong(String value, int maxLen) {
        return value == null || value.isBlank() || value.length() > maxLen;
    }

    private static NonRetryableEventException unprocessable(OutboxEvent event, String reason, Throwable cause) {
        return new NonRetryableEventException(
                "Cannot process " + event.eventType() + " for partition " + event.partitionKey() + ": " + reason,
                cause);
    }
}
