package io.github.joe830507.mercato.ordering.internal;

import static io.github.joe830507.mercato.ordering.internal.OrderStatus.CANCELLED;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.CANCELLING;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.COMPLETED;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.DELIVERED;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.EXPIRED;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.PAID;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.PENDING_PAYMENT;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.SHIPPED;

import io.github.joe830507.mercato.inventory.api.InventoryCommand;
import io.github.joe830507.mercato.inventory.api.InventoryCommandType;
import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.github.joe830507.mercato.libs.outbox.OutboxWriter;
import io.github.joe830507.mercato.ordering.internal.OrderRepository.LockedOrder;
import io.github.joe830507.mercato.ordering.internal.OrderTransitionResult.Outcome;
import io.github.joe830507.mercato.ordering.internal.OrderingMetrics.LockOperation;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Single entry point for all order status transitions (docs/design/ordering.md Section 1.3 & Section 3).
 *
 * <ul>
 *   <li>Locks the order row with {@code SELECT ... FOR UPDATE} (or {@code SKIP LOCKED} for background scans).
 *   <li>Applies CAS update ({@code WHERE order_id = :id AND status = :expected}) and writes gapless
 *       {@code order_status_history} plus Outbox commands in the same local transaction.
 *   <li>When a {@code BUYER} or {@code STAFF} transition is rejected, rolls back the main transaction first
 *       (releasing the row lock on {@code orders}) and then records {@code order_transition_rejections} in
 *       an independent transaction. {@code SYSTEM} and {@code PAYMENT} actors never write rejections.
 * </ul>
 */
@Service
class OrderStateMachine {

    static final String EVENT_SOURCE = "mercato/ordering";

    private static final Logger log = LoggerFactory.getLogger(OrderStateMachine.class);

    private final OrderRepository repository;
    private final OutboxWriter outboxWriter;
    private final OrderingMetrics metrics;
    private final Clock clock;
    private final UuidV7Generator uuidGenerator;
    private final TransactionTemplate mainTransaction;
    private final TransactionTemplate rejectionTransaction;

    OrderStateMachine(
            OrderRepository repository,
            OutboxWriter outboxWriter,
            OrderingMetrics metrics,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.outboxWriter = Objects.requireNonNull(outboxWriter, "outboxWriter must not be null");
        this.metrics = Objects.requireNonNull(metrics, "metrics must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.uuidGenerator = new UuidV7Generator(clock);

        this.mainTransaction = new TransactionTemplate(transactionManager);
        this.mainTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.mainTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);

        this.rejectionTransaction = new TransactionTemplate(transactionManager);
        this.rejectionTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.rejectionTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Records the initial version-1 creation history row inside the caller's active order-creation
     * transaction (docs/design/ordering.md Section 3.2: {@code trigger_code = CHECKOUT},
     * {@code actor_type = BUYER}, {@code from_status = null}, {@code to_status = PENDING_PAYMENT}).
     */
    void recordCreationHistory(String orderId, String buyerId, String correlationId, Instant createdAt) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException(
                    "recordCreationHistory must be invoked within an active database transaction");
        }
        requireNonBlank(orderId, "orderId");
        requireNonBlank(buyerId, "buyerId");
        requireNonBlank(correlationId, "correlationId");
        Objects.requireNonNull(createdAt, "createdAt must not be null");

        repository.insertStatusHistory(
                orderId,
                1L,
                null,
                PENDING_PAYMENT,
                OrderTrigger.CHECKOUT,
                OrderActorType.BUYER,
                buyerId,
                null,
                correlationId,
                createdAt.truncatedTo(ChronoUnit.MICROS));
    }

    /**
     * Executes a single order state transition per docs/design/ordering.md Section 3.2 & 3.3.
     */
    OrderTransitionResult transition(OrderTransitionRequest request) {
        return transition(request, (order, result) -> { }).result();
    }

    static final class UnknownCommit extends RuntimeException {
        UnknownCommit(RuntimeException cause) {
            super("Order transition commit outcome unknown", cause);
        }
    }

    record Attempt(LockedOrder order, OrderTransitionResult result) {
    }

    /** Runs onSuccess under the row lock, before commit, only for a new transition. */
    Attempt transition(OrderTransitionRequest request, BiConsumer<LockedOrder, OrderTransitionResult> onSuccess) {
        Objects.requireNonNull(request, "request must not be null");
        if (request.actorType().isApiActor() && TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "API actor transitions must not run inside an outer transaction: "
                            + "the main transaction must roll back before recording order_transition_rejections");
        }

        LockOperation lockOperation = request.actorType() == OrderActorType.PAYMENT
                ? LockOperation.PAYMENT
                : LockOperation.TRANSITION;

        // JdbcTransactionManager can translate commit errors to the same exception as a query failure.
        boolean[] completedTransition = {false};
        Attempt attempt;
        try {
            attempt = Objects.requireNonNull(
                    mainTransaction.execute(tx -> {
                        Attempt work = executeInMainTransaction(request, tx, onSuccess);
                        completedTransition[0] = work.result().outcome() == Outcome.TRANSITIONED
                                && tx.isNewTransaction() && !tx.isRollbackOnly();
                        return work;
                    }),
                    "transition returned null");
        } catch (RuntimeException ex) {
            if (completedTransition[0]) {
                throw new UnknownCommit(ex);
            }
            metrics.countLockTimeout(lockOperation, ex);
            throw ex;
        }

        OrderTransitionResult result = attempt.result();
        // Only BUYER and STAFF rejections are persisted, and strictly AFTER the main transaction has
        // rolled back and released its row lock on orders (Section 3.3).
        if (result.outcome() == Outcome.REJECTED && request.actorType().isApiActor()) {
            recordRejectionInIndependentTransaction(request, result.currentStatus());
        }
        return attempt;
    }

    private Attempt executeInMainTransaction(
            OrderTransitionRequest request,
            org.springframework.transaction.TransactionStatus tx,
            BiConsumer<LockedOrder, OrderTransitionResult> onSuccess
    ) {
        repository.limitWaits();

        boolean isScan = request.trigger() == OrderTrigger.PAYMENT_TIMEOUT
                || request.trigger() == OrderTrigger.AUTO_COMPLETE;
        String buyerFilter = request.actorType() == OrderActorType.BUYER ? request.actorId() : null;

        Optional<LockedOrder> maybeOrder = repository.lockOrder(request.orderId(), buyerFilter, isScan);
        if (maybeOrder.isEmpty()) {
            if (request.actorType().isApiActor()) {
                tx.setRollbackOnly();
            }
            return new Attempt(null, isScan
                    ? OrderTransitionResult.skipped(request.orderId(), null)
                    : OrderTransitionResult.notFound(request.orderId()));
        }

        LockedOrder order = maybeOrder.get();
        OrderTransitionResult result = applyLocked(request, tx, order, isScan);
        if (result.outcome() == Outcome.TRANSITIONED) {
            onSuccess.accept(order, result);
            metrics.transitioned(request.trigger());
        }
        return new Attempt(order, result);
    }

    private OrderTransitionResult applyLocked(
            OrderTransitionRequest request,
            org.springframework.transaction.TransactionStatus tx,
            LockedOrder order,
            boolean isScan
    ) {
        OrderStatus current = order.status();

        if (request.actorType().isApiActor()
                && OrderTransitionRules.isIdempotentReplay(
                        current, request.trigger(), order.carrier(), order.trackingNumber(),
                        request.carrier(), request.trackingNumber())) {
            return OrderTransitionResult.alreadyInState(
                    order.orderId(), current, order.version(), order.updatedAt());
        }

        Optional<OrderStatus> maybeTarget = OrderTransitionRules.targetFor(
                current, request.trigger(), request.actorType());
        if (maybeTarget.isEmpty()) {
            if (isScan) {
                return OrderTransitionResult.skipped(order.orderId(), current);
            }
            if (request.actorType().isApiActor()) {
                tx.setRollbackOnly();
            }
            return OrderTransitionResult.rejected(
                    order.orderId(), current, order.version(), order.updatedAt());
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (request.trigger() == OrderTrigger.PAYMENT_TIMEOUT && now.isBefore(order.paymentDeadlineAt())) {
            return OrderTransitionResult.skipped(order.orderId(), current);
        }
        if (request.trigger() == OrderTrigger.AUTO_COMPLETE
                && (order.deliveredAt() == null
                        || now.isBefore(order.deliveredAt().plus(request.autoCompleteAfter())))) {
            return OrderTransitionResult.skipped(order.orderId(), current);
        }

        OrderStatus target = maybeTarget.get();
        String settledPaymentId = null;
        if (target == CANCELLING) {
            settledPaymentId = repository.findSettledPaymentId(order.checkoutId())
                    .filter(id -> !id.isBlank())
                    .orElseThrow(() -> {
                        log.error("Paid order {} (checkout {}) is missing settled_payment_id during cancellation",
                                order.orderId(), order.checkoutId());
                        return new IllegalStateException(
                                "Missing settled_payment_id for paid order " + order.orderId());
                    });
        }

        Instant paidAt = target == PAID ? request.paidAt().truncatedTo(ChronoUnit.MICROS) : null;
        String carrier = target == SHIPPED ? request.carrier() : null;
        String trackingNumber = target == SHIPPED ? request.trackingNumber() : null;
        Instant shippedAt = target == SHIPPED ? now : null;
        Instant deliveredAt = target == DELIVERED ? now : null;
        Instant completedAt = target == COMPLETED ? now : null;

        int updated = repository.compareAndSwapStatus(
                order.orderId(),
                current,
                target,
                paidAt,
                carrier,
                trackingNumber,
                shippedAt,
                deliveredAt,
                completedAt,
                now);
        if (updated != 1) {
            throw new IllegalStateException(
                    "CAS failed for order " + order.orderId()
                            + " from " + current + " to " + target + " (updated=" + updated + ")");
        }

        long newVersion = order.version() + 1L;
        repository.insertStatusHistory(
                order.orderId(),
                newVersion,
                current,
                target,
                request.trigger(),
                request.actorType(),
                request.actorId(),
                request.reason(),
                request.correlationId(),
                now);

        emitOutboxCommands(order, current, target, newVersion, request, settledPaymentId, now);

        return OrderTransitionResult.transitioned(order.orderId(), current, target, newVersion, now);
    }

    /**
     * Emits Outbox commands in topic-sorted order (Section 9):
     * {@code mercato.inventory.commands.v1} before {@code mercato.payment.commands.v1}.
     */
    private void emitOutboxCommands(
            LockedOrder order,
            OrderStatus from,
            OrderStatus to,
            long newVersion,
            OrderTransitionRequest request,
            String settledPaymentId,
            Instant now
    ) {
        if (from == PENDING_PAYMENT && to == PAID) {
            writeInventoryCommand(order, newVersion, InventoryCommandType.COMMIT, "commit", request, now);
        } else if (from == PENDING_PAYMENT && to == EXPIRED) {
            writeInventoryCommand(order, newVersion, InventoryCommandType.RELEASE, "release", request, now);
            if (request.trigger() == OrderTrigger.LATE_PAYMENT) {
                writeRefundCommand(
                        order,
                        request.latePaymentId(),
                        request.latePaymentAmountMinor(),
                        request.latePaymentCurrency(),
                        RefundReasonCode.LATE_PAYMENT,
                        request,
                        now);
            }
        } else if (from == PENDING_PAYMENT && to == CANCELLED) {
            writeInventoryCommand(order, newVersion, InventoryCommandType.RELEASE, "release", request, now);
        } else if (to == CANCELLING) {
            writeInventoryCommand(order, newVersion, InventoryCommandType.CANCEL_RESTOCK, "cancel_restock", request, now);
            writeRefundCommand(
                    order,
                    settledPaymentId,
                    order.totalAmountMinor(),
                    order.currency(),
                    RefundReasonCode.ORDER_CANCELLED,
                    request,
                    now);
        }
    }

    private void writeInventoryCommand(
            LockedOrder order,
            long newVersion,
            InventoryCommandType commandType,
            String idempotencySuffix,
            OrderTransitionRequest request,
            Instant now
    ) {
        EventEnvelope<InventoryCommand> envelope = EventEnvelope.<InventoryCommand>builder()
                .eventId(uuidGenerator.generate())
                .eventType(commandType.eventType())
                .schemaVersion(InventoryCommandType.SCHEMA_VERSION)
                .source(EVENT_SOURCE)
                .occurredAt(now)
                .aggregateType("order")
                .aggregateId(order.orderId())
                .aggregateVersion(newVersion)
                .partitionKey(order.checkoutId())
                .checkoutId(order.checkoutId())
                .sellerId(order.sellerId())
                .idempotencyKey(order.orderId() + ":v" + newVersion + ":" + idempotencySuffix)
                .correlationId(request.correlationId())
                .causationId(request.causationId())
                .data(new InventoryCommand(order.checkoutId()))
                .build();
        outboxWriter.write(InventoryCommandType.TOPIC, envelope);
    }

    private void writeRefundCommand(
            LockedOrder order,
            String paymentId,
            long amountMinor,
            String currency,
            RefundReasonCode reasonCode,
            OrderTransitionRequest request,
            Instant now
    ) {
        PaymentRequestRefundCommand payload = new PaymentRequestRefundCommand(
                order.checkoutId(),
                order.orderId(),
                paymentId,
                amountMinor,
                currency,
                reasonCode.name());
        EventEnvelope<PaymentRequestRefundCommand> envelope = EventEnvelope.<PaymentRequestRefundCommand>builder()
                .eventId(uuidGenerator.generate())
                .eventType(PaymentRequestRefundCommand.EVENT_TYPE)
                .schemaVersion(PaymentRequestRefundCommand.SCHEMA_VERSION)
                .source(EVENT_SOURCE)
                .occurredAt(now)
                .aggregateType("payment")
                .aggregateId(paymentId)
                .aggregateVersion(1L)
                .partitionKey(order.checkoutId())
                .checkoutId(order.checkoutId())
                .sellerId(order.sellerId())
                .idempotencyKey(paymentId + ":refund")
                .correlationId(request.correlationId())
                .causationId(request.causationId())
                .data(payload)
                .build();
        outboxWriter.write(EventTopics.PAYMENT_COMMANDS_V1, envelope);
    }

    private void recordRejectionInIndependentTransaction(
            OrderTransitionRequest request,
            OrderStatus currentStatus
    ) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        rejectionTransaction.executeWithoutResult(tx -> {
            repository.limitWaits();
            repository.insertTransitionRejection(
                    request.orderId(),
                    currentStatus,
                    request.trigger(),
                    request.actorType(),
                    request.actorId(),
                    request.correlationId(),
                    now);
            metrics.transitionRejected(request.trigger());
        });
    }

    private static void requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}
