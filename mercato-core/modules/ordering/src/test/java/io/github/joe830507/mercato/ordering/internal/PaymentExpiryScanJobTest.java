package io.github.joe830507.mercato.ordering.internal;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.inventory.api.InventoryCommandType;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * Verifies the 15-minute payment expiry scan job: exact Clock boundaries, SKIP LOCKED behavior,
 * 100-row keyset pagination with single-order failure isolation, and concurrent multi-instance scans
 * (docs/design/ordering.md Sections 6.2 & 6.3, ORD-QA-06).
 */
class PaymentExpiryScanJobTest extends OrderingTestBase {

    @Test
    void expiresOnlyOrdersAtOrPastDeadlineUsingInjectedClock() {
        Instant createdAt = BASE_TIME;
        Instant deadline = createdAt.plus(Duration.ofMinutes(15));
        SeededOrder order = seedPendingOrder(createdAt, deadline);
        PaymentExpiryScanJob job = new PaymentExpiryScanJob(
                repository, stateMachine, orderingMetrics, clock, TRANSACTIONS, Duration.ofSeconds(10));

        // 1 ms before deadline: stays PENDING_PAYMENT
        clock.set(deadline.minusMillis(1));
        job.scan();
        assertThat(orderStatus(order.orderId())).isEqualTo("PENDING_PAYMENT");
        assertThat(outboxEventsForCheckout(order.checkoutId())).isEmpty();

        // Exactly at deadline: expires with PAYMENT_TIMEOUT / SYSTEM / release_reservation
        clock.set(deadline);
        job.scan();
        assertThat(orderStatus(order.orderId())).isEqualTo("EXPIRED");
        assertThat(rejectionCount(order.orderId())).isZero();

        List<OutboxRow> events = outboxEventsForCheckout(order.checkoutId());
        assertThat(events).hasSize(1);
        assertThat(events.getFirst().topic()).isEqualTo(InventoryCommandType.TOPIC);
        assertThat(events.getFirst().eventType()).isEqualTo(InventoryCommandType.RELEASE.eventType());
        assertThat(events.getFirst().idempotencyKey()).isEqualTo(order.orderId() + ":v2:release");

        Double lastSuccess = meterRegistry.get(OrderingMetrics.SCAN_LAST_SUCCESS_METRIC_NAME)
                .tag("job", "expiry")
                .gauge()
                .value();
        assertThat(lastSuccess).isEqualTo((double) deadline.getEpochSecond());
    }

    @Test
    void skipsLockedOrderWithoutBlockingAndExpiresOtherOverdueOrders() throws Exception {
        Instant createdAt = BASE_TIME;
        Instant deadline = createdAt.plus(Duration.ofMinutes(15));
        SeededOrder lockedOrder = seedPendingOrder(createdAt, deadline);
        SeededOrder freeOrder = seedPendingOrder(createdAt, deadline);
        clock.set(deadline);

        PaymentExpiryScanJob job = new PaymentExpiryScanJob(
                repository, stateMachine, orderingMetrics, clock, TRANSACTIONS, Duration.ofSeconds(10));

        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService holder = Executors.newSingleThreadExecutor();
        try {
            Future<?> holdFuture = holder.submit(() -> TX.executeWithoutResult(tx -> {
                JDBC.sql("SELECT order_id FROM mercato_ordering.orders WHERE order_id = :id FOR UPDATE")
                        .param("id", lockedOrder.orderId())
                        .query(String.class)
                        .single();
                locked.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));

            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            job.scan();

            assertThat(orderStatus(freeOrder.orderId())).isEqualTo("EXPIRED");
            assertThat(orderStatus(lockedOrder.orderId())).isEqualTo("PENDING_PAYMENT");
            assertThat(rejectionCount(lockedOrder.orderId())).isZero();

            release.countDown();
            holdFuture.get(5, TimeUnit.SECONDS);

            // Next scan picks up the previously locked order cleanly
            job.scan();
            assertThat(orderStatus(lockedOrder.orderId())).isEqualTo("EXPIRED");
        } finally {
            release.countDown();
            holder.shutdownNow();
        }
    }

    @Test
    void paginatesOver105OrdersAndIsolatesSingleOrderFailure() {
        Instant createdAt = BASE_TIME;
        Instant deadline = createdAt.plus(Duration.ofMinutes(15));
        List<SeededOrder> orders = new ArrayList<>();
        for (int i = 0; i < 105; i++) {
            orders.add(seedPendingOrder(createdAt, deadline.plusMillis(i)));
        }
        String failingOrderId = orders.get(10).orderId();
        clock.set(deadline.plusSeconds(5));

        AtomicBoolean failedOnce = new AtomicBoolean(false);
        OrderStateMachine flakyStateMachine = new OrderStateMachine(
                repository, outboxWriter, orderingMetrics, clock, TRANSACTIONS) {
            @Override
            OrderTransitionResult transition(OrderTransitionRequest request) {
                if (request.orderId().equals(failingOrderId) && failedOnce.compareAndSet(false, true)) {
                    throw new RuntimeException("simulated transient error on single order");
                }
                return super.transition(request);
            }
        };

        PaymentExpiryScanJob job = new PaymentExpiryScanJob(
                repository, flakyStateMachine, orderingMetrics, clock, TRANSACTIONS, Duration.ofSeconds(10));
        double failuresBefore = meterRegistry.get(OrderingMetrics.SCAN_FAILURES_METRIC_NAME)
                .tag("job", "expiry")
                .counter()
                .count();

        job.scan();

        double failuresAfter = meterRegistry.get(OrderingMetrics.SCAN_FAILURES_METRIC_NAME)
                .tag("job", "expiry")
                .counter()
                .count();
        assertThat(failuresAfter).isEqualTo(failuresBefore + 1.0);
        assertThat(orderStatus(failingOrderId)).isEqualTo("PENDING_PAYMENT");
        for (SeededOrder o : orders) {
            if (!o.orderId().equals(failingOrderId)) {
                assertThat(orderStatus(o.orderId())).isEqualTo("EXPIRED");
            }
        }

        // Next round expires the previously failed order
        job.scan();
        assertThat(orderStatus(failingOrderId)).isEqualTo("EXPIRED");
    }

    @Test
    void concurrentMultiInstanceScansExpireEachOrderOnceWithoutDuplicateRelease() throws Exception {
        Instant createdAt = BASE_TIME;
        Instant deadline = createdAt.plus(Duration.ofMinutes(15));
        List<SeededOrder> batch = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            batch.add(seedPendingOrder(createdAt, deadline));
        }
        clock.set(deadline);

        PaymentExpiryScanJob instanceA = new PaymentExpiryScanJob(
                repository, stateMachine, orderingMetrics, clock, TRANSACTIONS, Duration.ofSeconds(10));
        PaymentExpiryScanJob instanceB = new PaymentExpiryScanJob(
                repository, stateMachine, orderingMetrics, clock, TRANSACTIONS, Duration.ofSeconds(10));

        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> fa = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                instanceA.scan();
                return null;
            });
            Future<?> fb = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                instanceB.scan();
                return null;
            });
            fa.get(15, TimeUnit.SECONDS);
            fb.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        for (SeededOrder o : batch) {
            assertThat(orderStatus(o.orderId())).isEqualTo("EXPIRED");
            assertThat(outboxEventsForCheckout(o.checkoutId())).hasSize(1);
            assertThat(rejectionCount(o.orderId())).isZero();
        }
    }

    private String orderStatus(String orderId) {
        return JDBC.sql("SELECT status FROM mercato_ordering.orders WHERE order_id = :id")
                .param("id", orderId)
                .query(String.class)
                .single();
    }
}
