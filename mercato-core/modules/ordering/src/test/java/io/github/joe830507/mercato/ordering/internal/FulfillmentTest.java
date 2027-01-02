package io.github.joe830507.mercato.ordering.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.api.MercatoRole;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class FulfillmentTest extends OrderingTestBase {
    @ParameterizedTest
    @CsvSource({"王,○", "王明,王○", "王小明,王○明", "歐陽小明,歐○明", "𠀀王😀,𠀀○😀", "John,J***",
            "John Smith,J*** S***", "😀foo,😀***"})
    void masksUnicodeNames(String name, String masked) {
        var recipient = AdminOrderQueries.MaskedRecipient.mask(name, "0912345678");
        assertThat(recipient.name()).isEqualTo(masked);
        assertThat(recipient.phone()).isEqualTo("0912-***-678");
    }

    private AutoCompleteJob job(int days) {
        return new AutoCompleteJob(repository, stateMachine, orderingMetrics, clock, TRANSACTIONS,
                Duration.ofMinutes(10), Duration.ofDays(days));
    }

    private String status(String id) {
        return JDBC.sql("SELECT status FROM mercato_ordering.orders WHERE order_id = ?")
                .param(id).query(String.class).single();
    }

    @Test
    void exactDeadlineAndConfigurableDelay() {
        for (int days : new int[]{7, 3}) {
            var order = seedOrderInStatus(OrderStatus.DELIVERED);
            var job = job(days);
            var deadline = BASE_TIME.plus(Duration.ofDays(days));
            clock.set(deadline.minusMillis(1));
            job.scan();
            assertThat(status(order.orderId())).isEqualTo("DELIVERED");
            clock.set(deadline.plusNanos(999));
            job.scan();
            job.scan();
            assertThat(status(order.orderId())).isEqualTo("COMPLETED");
            assertThat(JDBC.sql("""
                    SELECT occurred_at FROM mercato_ordering.order_status_history
                    WHERE order_id = ? AND trigger_code = 'AUTO_COMPLETE' AND actor_type = 'SYSTEM'
                      AND actor_id IS NULL AND order_version = 6
                    """).param(order.orderId()).query((rs, i) -> rs.getTimestamp(1).toInstant()).single())
                    .isEqualTo(deadline);
            clock.set(BASE_TIME);
        }
    }

    @Test
    void concurrentReceiptAndScanWriteOneCompletion() throws Exception {
        var order = seedOrderInStatus(OrderStatus.DELIVERED);
        clock.set(BASE_TIME.plus(Duration.ofDays(7)));
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var scan = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                job(7).scan();
                return null;
            });
            barrier.await(5, TimeUnit.SECONDS);
            var result = stateMachine.transition(OrderTransitionRequest.confirmReceipt(
                    order.orderId(), order.buyerId(), "corr-confirm"));
            scan.get(10, TimeUnit.SECONDS);
            assertThat(result.currentStatus()).isEqualTo(OrderStatus.COMPLETED);
            assertThat(result.version()).isEqualTo(6);
            assertThat(rejectionCount(order.orderId())).isZero();
            assertThat(JDBC.sql("""
                    SELECT count(*) FROM mercato_ordering.order_status_history
                     WHERE order_id = ? AND to_status = 'COMPLETED'
                    """).param(order.orderId()).query(Integer.class).single()).isOne();
        }
    }

    @Test
    void auditFailureRollsBackSuccessAndCountsFailedDenial() {
        var writer = mock(AuditLogWriter.class);
        when(writer.recordSuccess(any())).thenThrow(new IllegalStateException("audit unavailable"));
        when(writer.recordDenied(any())).thenThrow(new IllegalStateException("audit unavailable"));
        var service = new OrderFulfillment(stateMachine, writer, meterRegistry);
        var actor = new AuthenticatedActor(STAFF, ActorRealm.STAFF, Set.of(MercatoRole.OPERATOR),
                Set.of("order:ship"), "correlation", null);
        var id = seedOrderInStatus(OrderStatus.PAID).orderId();
        assertThatThrownBy(() -> service.execute(actor, OrderTransitionRequest.accept(id, STAFF, "corr")))
                .isInstanceOf(IllegalStateException.class).hasMessage("audit unavailable");
        assertThat(status(id)).isEqualTo("PAID");
        assertThatThrownBy(() -> service.execute(actor, OrderTransitionRequest.deliver(id, STAFF, "corr")))
                .isInstanceOf(BuyerOrderProblem.class);
        assertThat(rejectionCount(id)).isOne();
        assertThat(meterRegistry.counter("mercato_audit_write_failed_total").count()).isEqualTo(1);
    }

    @Test
    void failedCandidateDoesNotBlockNextPageAndRetriesNextScan() {
        clock.set(BASE_TIME.minus(Duration.ofDays(30)));
        var first = seedOrderInStatus(OrderStatus.DELIVERED);
        clock.advanceMillis(1);
        for (int i = 1; i < AutoCompleteJob.BATCH_SIZE; i++) {
            seedOrderInStatus(OrderStatus.DELIVERED);
        }
        clock.advanceMillis(1);
        var last = seedOrderInStatus(OrderStatus.DELIVERED);
        var flaky = new OrderStateMachine(repository, outboxWriter, orderingMetrics, clock, TRANSACTIONS) {
            @Override
            OrderTransitionResult transition(OrderTransitionRequest request) {
                if (request.orderId().equals(first.orderId())) {
                    throw new IllegalStateException("simulated failure");
                }
                return super.transition(request);
            }
        };
        clock.set(BASE_TIME);
        new AutoCompleteJob(repository, flaky, orderingMetrics, clock, TRANSACTIONS,
                Duration.ofMinutes(10), Duration.ofDays(7)).scan();
        assertThat(status(first.orderId())).isEqualTo("DELIVERED");
        assertThat(status(last.orderId())).isEqualTo("COMPLETED");
        job(7).scan();
        assertThat(status(first.orderId())).isEqualTo("COMPLETED");
    }
}
