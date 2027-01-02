package io.github.joe830507.mercato.ordering.internal;

import static io.github.joe830507.mercato.inventory.api.ReserveResult.Outcome.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.networknt.schema.InputFormat;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.SpecificationVersion;
import io.github.joe830507.mercato.catalog.api.*;
import io.github.joe830507.mercato.inventory.api.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class CheckoutTest extends OrderingTestBase {
    final CheckoutPolicy policy = new CheckoutPolicy(Duration.ofSeconds(30), Duration.ofMinutes(2), 50, true, 10);
    final CheckoutStore store = spy(new CheckoutStore(JDBC, OBJECT_MAPPER, clock, TRANSACTIONS, orderingMetrics, policy));
    final CheckoutOrderWriter writer = spy(new CheckoutOrderWriter(JDBC, OBJECT_MAPPER, stateMachine, outboxWriter, clock));
    final InventoryModuleApi inventory = mock(InventoryModuleApi.class);
    final CatalogModuleApi catalog = mock(CatalogModuleApi.class);
    final CheckoutRateLimiter limiter = mock(CheckoutRateLimiter.class);
    final CheckoutInput input = new CheckoutInput(newId("buyer"), "key",
            List.of(new CheckoutInput.Item(newId("sku"), 2, 100)),
            new CheckoutInput.Recipient("privateName", "0912345678", "privateAddress"));
    final String sku = input.items().getFirst().skuId();
    final CheckoutService service = service(store);

    CheckoutService service(CheckoutStore database) {
        return new CheckoutService(database, writer, catalog, inventory, limiter, policy, clock, orderingMetrics);
    }

    SkuOffer offer(String id, String seller, long price) {
        return new SkuOffer(new SkuSnapshot(id, seller, "blue", SkuStatus.ACTIVE, price, "TWD",
                4, "code", List.of(new SkuAttribute("color", "blue")), null), "prd", "title", ProductStatus.ACTIVE);
    }

    @BeforeEach
    void setup() {
        when(limiter.allow(any(), any())).thenReturn(true);
        when(catalog.findSkus(any())).thenReturn(List.of(offer(sku, SELLER, 100)));
        when(inventory.reserve(any(), any(), any())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return ReserveResult.of(RESERVED);
        });
        when(inventory.release(any())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            return new CommandResult(CommandResult.Outcome.APPLIED, ReservationStatus.RELEASED);
        });
    }

    CheckoutResult run() {
        return service.checkout(input, "correlation");
    }

    String body(CheckoutResult result) {
        return OBJECT_MAPPER.writeValueAsString(result.body());
    }

    @Test
    void receiptEventHistoryAndReplayShareTheMicrosecondSnapshot() throws Exception {
        Instant start = Instant.parse("2027-01-01T16:00:00.123456999Z");
        clock.set(start);
        CheckoutResult first = run();
        assertThat(first.status()).isEqualTo(201);
        var order = (CheckoutOrderWriter.Receipt) first.body();
        assertThat(order.createdAt()).isEqualTo("2027-01-01T16:00:00.123456Z");
        assertThat(order.paymentDeadlineAt()).isEqualTo(order.createdAt().plusSeconds(900));
        assertThat(order.orderNo()).matches("ORD-20270102-[2-9A-HJKMNP-TV-Z]{6}");
        assertThat(order.totalAmountMinor()).isEqualTo(200);
        verify(inventory).reserve(eq(order.checkoutId()), eq(order.paymentDeadlineAt()), any());
        assertThat(body(first)).isEqualTo(body(run()));
        verify(limiter).allow(any(), any());
        assertThat(body(first)).doesNotContain("status", "private", "0912345678");
        var events = outboxEventsForCheckout(order.checkoutId());
        assertThat(events).hasSize(1);
        var event = events.getFirst();
        assertThat(event.topic()).isEqualTo("mercato.order.events.v1");
        assertThat(event.idempotencyKey()).isEqualTo(order.orderId() + ":v1:created");
        assertThat(event.payload()).doesNotContain("private", "0912345678", input.hash());
        var schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12,
                builder -> builder.schemaRegistryConfig(SchemaRegistryConfig.builder()
                        .formatAssertionsEnabled(true).build())).getSchema(Files.readString(
                Path.of("../../contracts/json-schema/order-created.v1.schema.json")), InputFormat.JSON);
        assertThat(schema.validate(event.payload(), InputFormat.JSON)).isEmpty();
        var payload = OBJECT_MAPPER.readTree(event.payload());
        assertThat(payload.get("checkoutId").asString()).isEqualTo(order.checkoutId());
        assertThat(payload.at("/data/customerId").asString()).isEqualTo(input.buyer());
        assertThat(payload.at("/data/expiresAt").asString()).isEqualTo(order.paymentDeadlineAt().toString());
        assertThat(payload.at("/data/items/0/quantity").asInt()).isEqualTo(2);
        verify(inventory, never()).release(any());
    }

    @ParameterizedTest
    @ValueSource(ints = {29999, 30000, 119999, 120000})
    void boundWithoutSession(int age) {
        store.bind(input, input.hash(), UUID.randomUUID());
        clock.advanceMillis(age);
        long start = System.nanoTime();
        assertThat(run().status()).isEqualTo(age < 30000 ? 409 : 201);
        if (age < 30000) {
            assertThat(System.nanoTime() - start).isGreaterThanOrEqualTo(TimeUnit.SECONDS.toNanos(5));
            verifyNoInteractions(catalog, inventory);
        }
    }

    CheckoutStore.Request bindAndOpen() {
        var lease = store.bind(input, input.hash(), UUID.randomUUID());
        store.open(lease, List.of(CheckoutStore.Line.from(offer(sku, SELLER, 100), 2)));
        return store.find(input);
    }

    @ParameterizedTest
    @ValueSource(ints = {30000, 119999, 120000, 120001})
    void interruptedBeforeAndAfterReservation(int age) {
        var lease = bindAndOpen();
        clock.advanceMillis(age);
        if (age < 120000) {
            when(catalog.findSkus(any())).thenReturn(List.of(offer(sku, SELLER, 200)));
            when(inventory.reserve(any(), any(), any())).thenReturn(ReserveResult.of(
                    age == 30000 ? RESERVED : ALREADY_RESERVED));
            assertThat(run().status()).isEqualTo(201);
            verify(inventory).reserve(eq(lease.checkoutId()), eq(BASE_TIME.plusSeconds(900)), any());
            verify(inventory, never()).release(any());
            verify(catalog, never()).findSkus(any());
        } else {
            assertThat(run().status()).isEqualTo(201);
            verify(inventory).release(lease.checkoutId());
            assertThat(store.find(input).checkoutId()).isNotEqualTo(lease.checkoutId());
        }
    }

    @Test
    void crashDuringReleaseRollsBackBothAndLeavesLeaseForNextOwner() {
        var lease = bindAndOpen();
        clock.advanceMillis(120000);
        doAnswer(call -> {
            JDBC.sql("CREATE TABLE mercato_ordering.rollback_probe (id int)").update();
            throw new IllegalArgumentException("privateName");
        }).doReturn(new CommandResult(CommandResult.Outcome.APPLIED, ReservationStatus.RELEASED))
                .when(inventory).release(any());
        assertThat(run().status()).isEqualTo(503);
        verify(inventory).release(lease.checkoutId());
        assertThat(store.resume(store.find(input)).id()).isEqualTo(lease.checkoutId());
        assertThat(JDBC.sql("SELECT to_regclass('mercato_ordering.rollback_probe') IS NULL")
                .query(Boolean.class).single()).isTrue();
        clock.advanceMillis(30000);
        assertThat(run().status()).isEqualTo(201);
    }

    @ParameterizedTest
    @ValueSource(strings = {"beforeReserve", "afterReserve", "beforeCreate", "beforeCompensation"})
    void pausedOwnerCannotWriteOrReleaseAfterTakeover(String point) throws Exception {
        var paused = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var first = new AtomicBoolean(true);
        Runnable pause = () -> {
            if (first.getAndSet(false)) {
                paused.countDown();
                try {
                    assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
        };
        switch (point) {
            case "beforeReserve" -> doAnswer(call -> {
                Object session = call.callRealMethod();
                pause.run();
                return session;
            }).when(store).open(any(), any());
            case "afterReserve" -> doAnswer(call -> {
                pause.run();
                return ReserveResult.of(RESERVED);
            }).when(inventory).reserve(any(), any(), any());
            case "beforeCreate" -> doAnswer(call -> {
                pause.run();
                return call.callRealMethod();
            }).when(store).create(any(), any(), any(), any(), any());
            case "beforeCompensation" -> {
                doThrow(new IllegalArgumentException("privateAddress")).doReturn(ReserveResult.of(ALREADY_RESERVED))
                        .when(inventory).reserve(any(), any(), any());
                doAnswer(call -> {
                    pause.run();
                    return call.callRealMethod();
                }).when(store).compensate(any(), any(), any(), anyBoolean());
            }
        }
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var old = pool.submit(this::run);
            assertThat(paused.await(5, TimeUnit.SECONDS)).isTrue();
            clock.advanceMillis(30001);
            var takeover = run();
            resume.countDown();
            assertThat(takeover.status()).isEqualTo(201);
            assertThat(OBJECT_MAPPER.readTree(body(old.get()))).isEqualTo(OBJECT_MAPPER.readTree(body(takeover)));
            verify(inventory, never()).release(any());
            assertThat(outboxEventsForCheckout(store.find(input).checkoutId())).hasSize(1);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void disconnectAtCommit(boolean committed) {
        var disconnect = new AtomicBoolean();
        doAnswer(call -> {
            call.callRealMethod();
            disconnect.set(true);
            return null;
        }).when(writer).publish(any(), any(), any(), any());
        var manager = new JdbcTransactionManager(DATA_SOURCE) {
            @Override protected void doCommit(DefaultTransactionStatus status) {
                if (!disconnect.getAndSet(false)) {
                    super.doCommit(status);
                    return;
                }
                if (committed) {
                    super.doCommit(status);
                }
                try {
                    DataSourceUtils.getConnection(DATA_SOURCE).close();
                } catch (SQLException e) {
                    throw new AssertionError(e);
                }
                super.doCommit(status);
            }
        };
        var database = new CheckoutStore(JDBC, OBJECT_MAPPER, clock, manager, orderingMetrics, policy);
        var result = service(database).checkout(input, "corr");
        assertThat(result.status()).isEqualTo(committed ? 201 : 500);
        verify(inventory, times(committed ? 0 : 1)).release(any());
        assertThat(run().status()).isEqualTo(201);
        assertThat(outboxEventsForCheckout(store.find(input).checkoutId())).hasSize(1);
        assertThat(JDBC.sql("SELECT count(*) FROM mercato_ordering.orders WHERE buyer_id=?")
                .param(input.buyer()).query(Integer.class).single()).isOne();
    }

    @Test
    void expirationAndUnexpectedOutcomesReleaseAndAllowImmediateRetry() {
        doAnswer(call -> {
            clock.advanceMillis(900000);
            return ReserveResult.of(RESERVED);
        }).doReturn(ReserveResult.of(LINES_MISMATCH)).doThrow(new IllegalArgumentException("privateAddress"))
                .doReturn(ReserveResult.of(CHECKOUT_CLOSED), ReserveResult.of(CHECKOUT_CLOSED), ReserveResult.of(RESERVED))
                .when(inventory).reserve(any(), any(), any());
        assertThat(run().status()).isEqualTo(500);
        assertThat(run().status()).isEqualTo(500);
        assertThat(run().status()).isEqualTo(503);
        assertThat(run().status()).isEqualTo(503);
        verify(inventory, times(5)).release(any());
        assertThat(run().status()).isEqualTo(201);
    }

    @Test
    void fiveCollisionsRollBackAndTwoCollisionsCanRecover() {
        String taken = seedPendingOrder().orderNo();
        doReturn(taken).when(writer).number(any());
        assertThat(run().status()).isEqualTo(500);
        verify(writer, times(5)).number(any());
        verify(inventory).release(any());
        doReturn(taken, taken, nextOrderNo()).when(writer).number(any());
        assertThat(run().status()).isEqualTo(201);
    }

    @Test
    void conflictAtBothStagesAndCrossSellerGuard() {
        var lease = store.bind(input, input.hash(), UUID.randomUUID());
        var changed = new CheckoutInput(input.buyer(), input.key(), List.of(input.items().getFirst(),
                new CheckoutInput.Item("z", 1, 100)), input.recipient());
        assertThat(service.checkout(changed, "corr")).isEqualTo(CheckoutResult.CONFLICT);
        store.compensate(lease, inventory, CheckoutResult.UNAVAILABLE, false);
        assertThat(run().status()).isEqualTo(201);
        assertThat(service.checkout(changed, "corr")).isEqualTo(CheckoutResult.CONFLICT);
        when(catalog.findSkus(any())).thenReturn(List.of(offer(sku, SELLER, 100), offer("z", "other", 100)));
        assertThat(service.checkout(new CheckoutInput(input.buyer(), "other", changed.items(), input.recipient()),
                "corr").status()).isEqualTo(500);
        verify(inventory).reserve(any(), any(), any());
    }

    @Test
    void twentyWaitersReturnConnectionsAndCapAtFifty() throws Exception {
        var lease = store.bind(input, input.hash(), UUID.randomUUID());
        var other = new CheckoutInput(newId("buyer"), input.key(), input.items(), input.recipient());
        var pool = DATA_SOURCE.getHikariPoolMXBean();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            DATA_SOURCE.setMinimumIdle(0);
            DATA_SOURCE.setMaximumPoolSize(2);
            pool.softEvictConnections();
            try {
                var waiting = org.springframework.test.util.ReflectionTestUtils.getField(service, "waiters");
                var permits = (java.util.concurrent.Semaphore) waiting;
                var calls = new java.util.ArrayList<java.util.concurrent.Future<CheckoutResult>>();
                for (int i = 1; i <= 50; i++) {
                    calls.add(threads.submit(this::run));
                    if (i == 20 || i == 50) {
                        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                        while (permits.availablePermits() != 50 - i && System.nanoTime() < end) {
                            Thread.sleep(10);
                        }
                        assertThat(permits.availablePermits()).isEqualTo(50 - i);
                        if (i == 20) {
                            assertThat(service.checkout(other, "other").status()).isEqualTo(201);
                            assertThat(pool.getTotalConnections()).isLessThanOrEqualTo(2);
                        }
                    }
                }
                assertThat(run()).isEqualTo(CheckoutResult.BUSY);
                store.reject(lease, CheckoutResult.rejected("ITEM_UNAVAILABLE", List.of(java.util.Map.of("skuId", sku))));
                for (var call : calls) {
                    assertThat(call.get().code()).isEqualTo("ITEM_UNAVAILABLE");
                }
                assertThat(permits.availablePermits()).isEqualTo(50);
            } finally {
                DATA_SOURCE.setMaximumPoolSize(32);
                DATA_SOURCE.setMinimumIdle(32);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void takeoverQueuesBehindCommitOrTimesOutAsBusy(boolean timeout) throws Exception {
        var locked = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        doAnswer(call -> {
            locked.countDown();
            assertThat(resume.await(9, TimeUnit.SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(writer).insert(any(), any(), any());
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var owner = pool.submit(this::run);
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            clock.advanceMillis(30001);
            var contender = pool.submit(this::run);
            if (timeout) {
                assertThat(contender.get(7, TimeUnit.SECONDS)).isEqualTo(CheckoutResult.BUSY);
                assertThat(meterRegistry.counter(OrderingMetrics.LOCK_TIMEOUTS_METRIC_NAME,
                        "operation", "checkout").count()).isGreaterThanOrEqualTo(1);
            } else {
                Thread.sleep(200);
                assertThat(contender.isDone()).isFalse();
            }
            resume.countDown();
            assertThat(owner.get().status()).isEqualTo(201);
            if (!timeout) {
                assertThat(body(contender.get())).isEqualTo(body(owner.get()));
            }
            verify(inventory, never()).release(any());
        }
    }

    static class Crash extends Error {}

    @ParameterizedTest
    @ValueSource(ints = {29999, 30000, 119999, 120000})
    void processDeathBetweenOutboxWriteAndCommit(int age) {
        doAnswer(call -> {
            call.callRealMethod();
            throw new Crash();
        }).doCallRealMethod().when(writer).publish(any(), any(), any(), any());
        assertThatThrownBy(this::run).isInstanceOf(Crash.class);
        var original = store.find(input);
        assertThat(outboxEventsForCheckout(original.checkoutId())).isEmpty();
        assertThat(store.resume(original).id()).isEqualTo(original.checkoutId());
        clock.advanceMillis(age);
        if (age < 30000) {
            assertThat(run()).isEqualTo(CheckoutResult.BUSY);
        } else {
            assertThat(run().status()).isEqualTo(201);
            assertThat(store.find(input).checkoutId().equals(original.checkoutId())).isEqualTo(age < 120000);
            verify(inventory, times(age < 120000 ? 0 : 1)).release(original.checkoutId());
        }
    }

    @Test
    void dependencyExceptionsCannotBecomeInputProblems() {
        when(catalog.findSkus(any())).thenThrow(new IllegalArgumentException("privateName"))
                .thenReturn(List.of(offer(sku, SELLER, 100)));
        assertThat(run()).isEqualTo(CheckoutResult.UNAVAILABLE);
        assertThat(store.find(input).token()).isNull();
        verifyNoInteractions(inventory);
        assertThat(run().status()).isEqualTo(201);
        assertThat(meterRegistry.counter("mercato_ordering_dependency_failures_total", "dependency", "catalog")
                .count()).isOne();
        assertThat(meterRegistry.counter("mercato_ordering_checkout_compensations_total", "result", "released")
                .count()).isZero();
    }


    static java.util.stream.Stream<Arguments> interruptions() {
        return java.util.stream.Stream.of("open", "held", "committed", "compensating").flatMap(point ->
                java.util.stream.Stream.of(29999, 30000, 119999, 120000)
                        .map(age -> Arguments.of(point, age)));
    }

    @ParameterizedTest
    @MethodSource("interruptions")
    void crashMatrix(String point, int age) {
        switch (point) {
            case "open" -> doThrow(new Crash()).doReturn(ReserveResult.of(RESERVED))
                    .when(inventory).reserve(any(), any(), any());
            case "held" -> {
                doThrow(new Crash()).doCallRealMethod().when(store).create(any(), any(), any(), any(), any());
                doReturn(ReserveResult.of(RESERVED), ReserveResult.of(ALREADY_RESERVED))
                        .when(inventory).reserve(any(), any(), any());
            }
            case "committed" -> doAnswer(call -> {
                call.callRealMethod();
                throw new Crash();
            }).when(store).create(any(), any(), any(), any(), any());
            case "compensating" -> {
                doThrow(new IllegalStateException()).doReturn(ReserveResult.of(ALREADY_RESERVED))
                        .when(inventory).reserve(any(), any(), any());
                doThrow(new Crash()).doReturn(new CommandResult(CommandResult.Outcome.APPLIED, ReservationStatus.RELEASED))
                        .when(inventory).release(any());
            }
        }
        assertThatThrownBy(this::run).isInstanceOf(Crash.class);
        var original = store.find(input);
        assertThat(original.checkoutId()).isNotNull();
        clock.advanceMillis(age);
        if (point.equals("committed")) {
            assertThat(run().status()).isEqualTo(201);
            verify(inventory, never()).release(any());
            verify(inventory).reserve(any(), any(), any());
        } else if (age < 30000) {
            assertThat(run()).isEqualTo(CheckoutResult.BUSY);
            assertThat(store.find(input).token()).isEqualTo(original.token());
        } else {
            assertThat(run().status()).isEqualTo(201);
            assertThat(store.find(input).checkoutId().equals(original.checkoutId())).isEqualTo(age < 120000);
            int releases = (point.equals("compensating") ? 1 : 0) + (age >= 120000 ? 1 : 0);
            verify(inventory, times(releases)).release(original.checkoutId());
        }
    }

    @Test
    void competingOrdersWithTheSameFirstNumberBothCommit() throws Exception {
        String number = nextOrderNo();
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> {
            if (attempts.incrementAndGet() <= 2) {
                barrier.await(5, TimeUnit.SECONDS);
                return number;
            }
            return nextOrderNo();
        }).when(writer).number(any());
        var other = new CheckoutInput(newId("buyer"), input.key(), input.items(), input.recipient());
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = threads.submit(this::run);
            var b = threads.submit(() -> service.checkout(other, "other"));
            assertThat(a.get().status()).isEqualTo(201);
            assertThat(b.get().status()).isEqualTo(201);
            assertThat(attempts.get()).isEqualTo(3);
        }
    }


    @Test
    void writingTransactionHasLocalTimeoutsAndReadsCommittedData() {
        doAnswer(call -> {
            assertThat(JDBC.sql("SHOW lock_timeout").query(String.class).single()).isEqualTo("3s");
            assertThat(JDBC.sql("SHOW statement_timeout").query(String.class).single()).isEqualTo("5s");
            assertThat(JDBC.sql("SHOW transaction_timeout").query(String.class).single()).isEqualTo("10s");
            assertThat(JDBC.sql("SHOW transaction_isolation").query(String.class).single()).isEqualTo("read committed");
            return call.callRealMethod();
        }).when(writer).insert(any(), any(), any());
        assertThat(run().status()).isEqualTo(201);
    }

    @Test
    void staleOwnerGetsClosedAfterRestartAndCanOnlyReplay() throws Exception {
        var paused = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        doAnswer(call -> {
            paused.countDown();
            assertThat(resume.await(8, TimeUnit.SECONDS)).isTrue();
            return ReserveResult.of(CHECKOUT_CLOSED);
        }).doReturn(ReserveResult.of(RESERVED)).when(inventory).reserve(any(), any(), any());
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var old = threads.submit(this::run);
            assertThat(paused.await(5, TimeUnit.SECONDS)).isTrue();
            String id = store.find(input).checkoutId();
            clock.advanceMillis(120000);
            var takeover = run();
            resume.countDown();
            assertThat(takeover.status()).isEqualTo(201);
            assertThat(body(old.get())).isEqualTo(body(takeover));
            verify(inventory).release(id);
            verify(inventory, never()).release(store.find(input).checkoutId());
            verify(inventory, times(2)).reserve(any(), any(), any());
        }
    }

    @Test
    void failureAndCompensationLogsExposeReasonsAndSqlStateWithoutPii() {
        Logger logger = (Logger) LoggerFactory.getLogger(CheckoutService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            // 1. LINES_MISMATCH + compensation failure with SQLState and sensitive message
            doReturn(ReserveResult.of(LINES_MISMATCH)).when(inventory).reserve(any(), any(), any());
            doThrow(new RuntimeException("SQL leak privateName 0912345678",
                    new SQLException("DETAIL: (recipient)=(privateAddress)", "40001")))
                    .when(inventory).release(any());
            assertThat(run().status()).isEqualTo(500);
            var req = store.find(input);

            List<ILoggingEvent> errors = appender.list.stream()
                    .filter(e -> e.getLevel() == Level.ERROR).toList();
            assertThat(errors).anySatisfy(e -> assertThat(e.getFormattedMessage())
                    .contains("reason=LINES_MISMATCH")
                    .contains("request_id=" + req.id())
                    .contains("checkout_id=" + req.checkoutId()));
            assertThat(errors).anySatisfy(e -> assertThat(e.getFormattedMessage())
                    .contains("Checkout compensation failed")
                    .contains("cause=SQLException")
                    .contains("sql_state=40001")
                    .contains("request_id=" + req.id())
                    .contains("checkout_id=" + req.checkoutId()));

            // 2. CROSS_SELLER, ORDER_NO_COLLISION, SESSION_EXPIRED
            appender.list.clear();
            doReturn(new CommandResult(CommandResult.Outcome.APPLIED, ReservationStatus.RELEASED))
                    .when(inventory).release(any());

            var crossInput = new CheckoutInput(newId("buyer"), "cross-key",
                    List.of(new CheckoutInput.Item(sku, 1, 100), new CheckoutInput.Item("z", 1, 100)),
                    input.recipient());
            when(catalog.findSkus(any())).thenReturn(List.of(offer(sku, SELLER, 100), offer("z", "other", 100)));
            assertThat(service.checkout(crossInput, "corr").status()).isEqualTo(500);
            assertThat(appender.list).anySatisfy(e -> assertThat(e.getFormattedMessage())
                    .contains("reason=CROSS_SELLER").contains("request_id="));

            appender.list.clear();
            when(catalog.findSkus(any())).thenReturn(List.of(offer(sku, SELLER, 100)));
            when(inventory.reserve(any(), any(), any())).thenReturn(ReserveResult.of(RESERVED));
            String taken = seedPendingOrder().orderNo();
            doReturn(taken).when(writer).number(any());
            var collisionInput = new CheckoutInput(newId("buyer"), "coll-key", input.items(), input.recipient());
            assertThat(service.checkout(collisionInput, "corr").status()).isEqualTo(500);
            assertThat(appender.list).anySatisfy(e -> assertThat(e.getFormattedMessage())
                    .contains("reason=ORDER_NO_COLLISION").contains("request_id=").contains("checkout_id="));

            appender.list.clear();
            doCallRealMethod().when(writer).number(any());
            when(inventory.reserve(any(), any(), any())).thenAnswer(call -> {
                clock.advanceMillis(900000);
                return ReserveResult.of(RESERVED);
            });
            var expiredInput = new CheckoutInput(newId("buyer"), "exp-key", input.items(), input.recipient());
            assertThat(service.checkout(expiredInput, "corr").status()).isEqualTo(500);
            assertThat(appender.list).anySatisfy(e -> assertThat(e.getFormattedMessage())
                    .contains("reason=SESSION_EXPIRED").contains("request_id=").contains("checkout_id="));

            // No PII, SQL details, or content hash in any emitted log
            for (ILoggingEvent event : appender.list) {
                assertThat(event.getFormattedMessage()).doesNotContain(
                        "privateName", "0912345678", "privateAddress", "DETAIL:", "SQL leak", input.hash());
                assertThat(event.getThrowableProxy()).isNull();
            }
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void catalogTransactionTimeoutAbortsCumulativeQueriesOverFiveSeconds() {
        Logger logger = (Logger) LoggerFactory.getLogger(CheckoutService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            when(catalog.findSkus(any())).thenAnswer(call -> {
                assertThat(JDBC.sql("SHOW transaction_timeout").query(String.class).single()).isEqualTo("5s");
                JDBC.sql("SELECT pg_sleep(2.6)").query((rs, row) -> rs.getObject(1)).single();
                JDBC.sql("SELECT pg_sleep(2.6)").query((rs, row) -> rs.getObject(1)).single();
                return List.of(offer(sku, SELLER, 100));
            });
            long start = System.nanoTime();
            assertThat(run()).isEqualTo(CheckoutResult.UNAVAILABLE);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertThat(elapsedMillis).isGreaterThanOrEqualTo(4800).isLessThan(8500);
            assertThat(meterRegistry.counter("mercato_ordering_dependency_failures_total", "dependency", "catalog")
                    .count()).isOne();
            assertThat(meterRegistry.counter("mercato_ordering_checkout_compensations_total", "result", "released")
                    .count()).isZero();
            assertThat(appender.list).anySatisfy(e -> assertThat(e.getFormattedMessage())
                    .contains("reason=DEPENDENCY_CATALOG")
                    .contains("cause=")
                    .contains("request_id="));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

}
