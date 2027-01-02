package io.github.joe830507.mercato.ordering.internal;

import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.ordering.internal.OrderRepository.LockedOrder;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
class OrderFulfillment {
    private static final Logger log = LoggerFactory.getLogger(OrderFulfillment.class);
    private final OrderStateMachine machine;
    private final AuditLogWriter audit;
    private final Counter auditFailed;

    OrderFulfillment(OrderStateMachine machine, AuditLogWriter audit, MeterRegistry registry) {
        this.machine = machine;
        this.audit = audit;
        this.auditFailed = registry.counter("mercato_audit_write_failed_total");
    }

    record State(String orderId, String orderNo, OrderStatus status, Instant createdAt, Instant updatedAt,
                 Instant paymentDeadlineAt, Instant paidAt, Instant shippedAt, Instant deliveredAt, Instant completedAt) {
    }

    State execute(AuthenticatedActor actor, OrderTransitionRequest request) {
        boolean staff = request.actorType() == OrderActorType.STAFF;
        var attempt = machine.transition(request, (order, result) -> {
            if (staff) {
                boolean shipping = request.trigger() == OrderTrigger.SHIP;
                audit.recordSuccess(entry(actor, request)
                        .beforeState(snapshot(order.status(), order.version(), order.carrier(), order.trackingNumber()))
                        .afterState(snapshot(result.currentStatus(), result.version(),
                                shipping ? request.carrier() : order.carrier(),
                                shipping ? request.trackingNumber() : order.trackingNumber()))
                        .metadata(Map.of("orderNo", order.orderNo())).build());
            }
        });
        var result = attempt.result();
        var order = attempt.order();
        boolean changed = result.outcome() == OrderTransitionResult.Outcome.TRANSITIONED;
        return switch (result.outcome()) {
            case NOT_FOUND, REJECTED -> {
                var problem = order == null ? BuyerOrderProblem.notFound()
                        : BuyerOrderProblem.conflict(order.status(), request.trigger());
                if (staff) {
                    denied(actor, request, order, problem.code());
                }
                throw problem;
            }
            case TRANSITIONED, ALREADY_IN_STATE -> new State(order.orderId(), order.orderNo(), result.currentStatus(),
                    order.createdAt(), result.updatedAt(), order.paymentDeadlineAt(), order.paidAt(),
                    changed && result.currentStatus() == OrderStatus.SHIPPED ? result.updatedAt() : order.shippedAt(),
                    changed && result.currentStatus() == OrderStatus.DELIVERED ? result.updatedAt() : order.deliveredAt(),
                    changed && result.currentStatus() == OrderStatus.COMPLETED ? result.updatedAt() : order.completedAt());
            case SKIPPED -> throw new IllegalStateException("API transition cannot be skipped");
        };
    }

    private static AuditLogEntry.Builder entry(AuthenticatedActor actor, OrderTransitionRequest request) {
        return AuditLogEntry.builder().actor(actor).action("ORDER_" + request.trigger())
                .resourceType("order").resourceId(request.orderId());
    }

    private static Map<String, Object> snapshot(OrderStatus status, long version, String carrier, String tracking) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("status", status.name());
        fields.put("version", version);
        fields.put("carrier", carrier);
        fields.put("trackingNumber", tracking);
        return fields;
    }

    private void denied(AuthenticatedActor actor, OrderTransitionRequest request, LockedOrder order, String code) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("orderNo", order == null ? null : order.orderNo());
        metadata.put("currentStatus", order == null ? null : order.status().name());
        metadata.put("code", code);
        try {
            audit.recordDenied(entry(actor, request).metadata(metadata).build());
        } catch (RuntimeException ex) {
            auditFailed.increment();
            log.error("AUDIT_WRITE_FAILURE: DENIED order action={} correlation_id={} {}",
                    request.trigger(), actor.correlationId(), OrderFailureLog.describe(ex));
        }
    }
}
