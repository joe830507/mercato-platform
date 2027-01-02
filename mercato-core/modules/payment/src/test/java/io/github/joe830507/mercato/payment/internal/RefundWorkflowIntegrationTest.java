package io.github.joe830507.mercato.payment.internal;

import static io.github.joe830507.mercato.payment.internal.jooq.Tables.PAYMENTS;
import static io.github.joe830507.mercato.payment.internal.jooq.Tables.REFUNDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.github.joe830507.mercato.libs.outbox.InProcessEventPublisher;
import io.github.joe830507.mercato.libs.outbox.InboxGuard;
import io.github.joe830507.mercato.libs.outbox.OutboxProperties;
import io.github.joe830507.mercato.libs.outbox.OutboxRelay;
import io.github.joe830507.mercato.libs.outbox.OutboxWriter;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.github.joe830507.mercato.payment.internal.RefundEventContracts.RefundReasonCode;
import io.github.joe830507.mercato.payment.internal.RefundEventContracts.RefundRequestCommand;
import io.github.joe830507.mercato.payment.internal.RefundStateService.ClaimMode;
import io.github.joe830507.mercato.payment.internal.RefundStateService.ClaimedRefund;
import io.github.joe830507.mercato.payment.internal.gateway.ChargeRequest;
import io.github.joe830507.mercato.payment.internal.gateway.GuardedPaymentGateway;
import io.github.joe830507.mercato.payment.internal.gateway.IndeterminateReason;
import io.github.joe830507.mercato.payment.internal.gateway.PaymentGateway;
import io.github.joe830507.mercato.payment.internal.gateway.PaymentQuery;
import io.github.joe830507.mercato.payment.internal.gateway.PaymentResult;
import io.github.joe830507.mercato.payment.internal.gateway.RefundFailureCode;
import io.github.joe830507.mercato.payment.internal.gateway.RefundQuery;
import io.github.joe830507.mercato.payment.internal.gateway.RefundRequest;
import io.github.joe830507.mercato.payment.internal.gateway.RefundResult;
import io.github.joe830507.mercato.payment.internal.gateway.SettlementPage;
import io.github.joe830507.mercato.payment.internal.jooq.tables.records.RefundsRecord;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

/**
 * Integration tests for PAY4: refund command consumer, retry schedule, query-before-send,
 * 2-minute lease & pre-send expiry check (PAY-QA-08, PAY-QA-09), crash recovery, post-success
 * anomaly flags, and backlog metrics against real PostgreSQL 18.7.
 */
@Testcontainers
class RefundWorkflowIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    private static final Instant T0 = Instant.parse("2027-01-02T02:00:00.123456Z");
    private static final String HASH_A = "a".repeat(64);

    private static HikariDataSource rawDataSource;
    private static PlatformTransactionManager txManager;
    private static TransactionTemplate txTemplate;
    private static DSLContext dsl;
    private static NamedParameterJdbcTemplate namedJdbc;
    private static ObjectMapper objectMapper;
    private static MutableClock clock;
    private static SimpleMeterRegistry meterRegistry;
    private static OutboxWriter outboxWriter;
    private static OutboxRelay outboxRelay;
    private static InProcessEventPublisher publisher;
    private static RefundRepository repository;
    private static PaymentRefundMetrics metrics;
    private static RefundStateService stateService;
    private static RefundCommandConsumer consumer;
    private static ControllableGateway controllableGateway;
    private static RefundExecutor executor;

    @BeforeAll
    static void setUpAll() {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl(POSTGRES.getJdbcUrl());
        hc.setUsername(POSTGRES.getUsername());
        hc.setPassword(POSTGRES.getPassword());
        hc.setMaximumPoolSize(25);
        rawDataSource = new HikariDataSource(hc);

        Flyway.configure()
                .dataSource(rawDataSource)
                .schemas("mercato_outbox")
                .locations("classpath:db/migration/outbox")
                .load()
                .migrate();
        Flyway.configure()
                .dataSource(rawDataSource)
                .schemas("mercato_payment")
                .locations("classpath:db/migration/payment")
                .load()
                .migrate();

        TransactionAwareDataSourceProxy txAwareDs = new TransactionAwareDataSourceProxy(rawDataSource);
        txManager = new DataSourceTransactionManager(rawDataSource);
        txTemplate = new TransactionTemplate(txManager);
        dsl = DSL.using(txAwareDs, SQLDialect.POSTGRES);
        namedJdbc = new NamedParameterJdbcTemplate(txAwareDs);
        objectMapper = new ObjectMapper();
        clock = new MutableClock(T0);
        meterRegistry = new SimpleMeterRegistry();

        OutboxProperties outboxProps = new OutboxProperties();
        outboxWriter = new OutboxWriter(namedJdbc, objectMapper, clock, outboxProps);
        InboxGuard inboxGuard = new InboxGuard(namedJdbc, clock, outboxProps);
        publisher = new InProcessEventPublisher(txManager, namedJdbc);
        outboxRelay = new OutboxRelay(namedJdbc, txManager, publisher, clock, meterRegistry, outboxProps);

        PaymentProperties paymentProps = new PaymentProperties("mock", null, null, null, null, null, null);
        repository = new RefundRepository(dsl);
        metrics = new PaymentRefundMetrics(repository, clock, meterRegistry, txManager, Duration.ofDays(1));
        stateService = new RefundStateService(repository, outboxWriter, paymentProps, metrics, clock, txManager);
        consumer = new RefundCommandConsumer(publisher, inboxGuard, repository, stateService, objectMapper);
        consumer.subscribe();

        controllableGateway = new ControllableGateway();
        PaymentGateway guarded = new GuardedPaymentGateway(controllableGateway, meterRegistry);
        executor = new RefundExecutor(guarded, stateService, metrics, clock);
    }

    @AfterAll
    static void tearDownAll() {
        if (executor != null) {
            executor.destroy();
        }
        if (metrics != null) {
            metrics.destroy();
        }
        if (rawDataSource != null) {
            rawDataSource.close();
        }
    }

    @BeforeEach
    void resetState() {
        clock.set(T0);
        controllableGateway.reset();
        // refunds cannot be deleted (prevent_mutation trigger), so mark any leftover due rows SUCCEEDED
        // to isolate each test method's due-refund queue.
        dsl.execute("""
                UPDATE mercato_payment.refunds
                SET status = 'SUCCEEDED',
                    next_attempt_at = NULL,
                    lease_token = NULL,
                    settlement_method = 'PROVIDER',
                    provider_refund_id = 'mrf_cleanup_' || refund_id,
                    provider_processed_at = updated_at,
                    completed_at = updated_at
                WHERE status IN ('PENDING', 'PROCESSING')
                """);
        dsl.execute("TRUNCATE mercato_outbox.outbox_events, mercato_outbox.outbox_partitions, mercato_outbox.processed_events RESTART IDENTITY");
    }

    @Test
    void outboxRelayPreRegistersPaymentCommandsFailedCounterAtZero() {
        assertThat(meterRegistry.get(OutboxRelay.FAILED_METRIC_NAME)
                .tag("topic", EventTopics.PAYMENT_COMMANDS_V1)
                .counter()
                .count()).isEqualTo(0.0);
    }

    @Test
    void consumerAcceptsAllFiveReasonCodesWithoutCallingGatewayAndDeduplicatesConcurrently() throws Exception {
        for (RefundReasonCode reason : RefundReasonCode.values()) {
            String suffix = "rc_" + reason.name().toLowerCase();
            String paymentId = "pay_" + suffix;
            String checkoutId = "chk_" + suffix;
            insertSucceededPayment(paymentId, checkoutId, "mpt_" + suffix, 128000L, "TWD");
            enqueueRefundCommand(paymentId, checkoutId, "ord_" + suffix, 128000L, "TWD", reason.name(), null);
        }
        assertThat(outboxRelay.pollOnce()).isEqualTo(5);
        assertThat(controllableGateway.refundCallCount()).isEqualTo(0);
        assertThat(controllableGateway.queryCallCount()).isEqualTo(0);

        for (RefundReasonCode reason : RefundReasonCode.values()) {
            String paymentId = "pay_rc_" + reason.name().toLowerCase();
            RefundsRecord r = findRefundByPaymentId(paymentId);
            assertThat(r).isNotNull();
            assertThat(r.getStatus()).isEqualTo("PENDING");
            assertThat(r.getReasonCode()).isEqualTo(reason.name());
            assertThat(r.getAttemptCount()).isEqualTo(0);
            assertThat(r.getAutoRetry()).isTrue();
            assertThat(r.getNextAttemptAt()).isEqualTo(T0);
        }

        // 20 concurrent deliveries for the same payment (10 same eventId + 10 distinct eventIds) -> exactly 1 refund.
        String paymentId = "pay_conc_cmd";
        String checkoutId = "chk_conc_cmd";
        insertSucceededPayment(paymentId, checkoutId, "mpt_conc_cmd", 50000L, "TWD");
        UUID sharedEventId = new UuidV7Generator(clock).generate();

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(20);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                UUID eventId = (i < 10) ? sharedEventId : new UuidV7Generator(clock).generate();
                futures.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    EventEnvelope<RefundRequestCommand> env = buildRefundCommand(
                            eventId, paymentId, checkoutId, "ord_conc_cmd", 50000L, "TWD", "ORDER_CANCELLED");
                    String payload = objectMapper.writeValueAsString(env);
                    var outboxEvent = new io.github.joe830507.mercato.libs.outbox.OutboxEvent(
                            1L, eventId, "payment", paymentId, checkoutId, 1L,
                            RefundEventContracts.REQUEST_REFUND_EVENT_TYPE, 1,
                            EventTopics.PAYMENT_COMMANDS_V1, paymentId + ":refund",
                            "corr_conc", null, null, payload,
                            io.github.joe830507.mercato.libs.outbox.OutboxStatus.PENDING,
                            0, T0, null, T0, null, T0);
                    publisher.publish(outboxEvent);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        int count = dsl.fetchCount(REFUNDS, REFUNDS.PAYMENT_ID.eq(paymentId));
        assertThat(count).isEqualTo(1);
    }

    @Test
    void consumerRejectsInvalidCommandsAsNonRetryableAndMarksOutboxFailed() {
        double failedBefore = meterRegistry.get(OutboxRelay.FAILED_METRIC_NAME)
                .tag("topic", EventTopics.PAYMENT_COMMANDS_V1)
                .counter()
                .count();

        // 1. Missing payment
        UUID e1 = enqueueRefundCommand("pay_missing_1", "chk_bad_1", "ord_bad_1", 10000L, "TWD", "ORDER_CANCELLED", null);

        // 2. Payment not SUCCEEDED (PENDING)
        insertPendingPayment("pay_not_succ", "chk_bad_2", 10000L, "TWD");
        UUID e2 = enqueueRefundCommand("pay_not_succ", "chk_bad_2", "ord_bad_2", 10000L, "TWD", "ORDER_CANCELLED", null);

        // 3. Amount mismatch
        insertSucceededPayment("pay_amt_bad", "chk_bad_3", "mpt_amt_bad", 10000L, "TWD");
        UUID e3 = enqueueRefundCommand("pay_amt_bad", "chk_bad_3", "ord_bad_3", 9900L, "TWD", "ORDER_CANCELLED", null);

        // 4. Checkout mismatch
        insertSucceededPayment("pay_chk_bad", "chk_bad_4_real", "mpt_chk_bad", 10000L, "TWD");
        UUID e4 = enqueueRefundCommand("pay_chk_bad", "chk_bad_4_wrong", "ord_bad_4", 10000L, "TWD", "ORDER_CANCELLED", null);

        // 5. Invalid reasonCode
        insertSucceededPayment("pay_rsn_bad", "chk_bad_5", "mpt_rsn_bad", 10000L, "TWD");
        UUID e5 = enqueueRefundCommand("pay_rsn_bad", "chk_bad_5", "ord_bad_5", 10000L, "TWD", "NOT_A_REASON", null);

        assertThat(outboxRelay.pollOnce()).isEqualTo(5);

        for (UUID eventId : List.of(e1, e2, e3, e4, e5)) {
            String status = namedJdbc.queryForObject(
                    "SELECT status FROM mercato_outbox.outbox_events WHERE event_id = :id",
                    Map.of("id", eventId),
                    String.class);
            assertThat(status).isEqualTo("FAILED");
        }
        assertThat(meterRegistry.get(OutboxRelay.FAILED_METRIC_NAME)
                .tag("topic", EventTopics.PAYMENT_COMMANDS_V1)
                .counter()
                .count()).isEqualTo(failedBefore + 5.0);
        assertThat(dsl.fetchCount(REFUNDS, REFUNDS.PAYMENT_ID.in(
                "pay_missing_1", "pay_not_succ", "pay_amt_bad", "pay_chk_bad", "pay_rsn_bad"))).isZero();
    }

    @Test
    void failTwiceSucceedsOnThirdAttemptAndFailAlwaysEntersManualReviewAfterSixCalls() {
        // Case A: fail twice (0s, +1m), succeed on 3rd (+6m)
        String payA = "pay_fail_twice";
        insertSucceededPayment(payA, "chk_fail_twice", "mpt_fail_twice", 10000L, "TWD");
        enqueueRefundCommand(payA, "chk_fail_twice", "ord_fail_twice", 10000L, "TWD", "ORDER_CANCELLED", null);
        outboxRelay.pollOnce();
        String rfdA = findRefundByPaymentId(payA).getRefundId();

        AtomicInteger callsA = new AtomicInteger();
        controllableGateway.onQuery(rfdA, q -> new RefundResult.NotFound());
        controllableGateway.onRefund(rfdA, req -> {
            if (callsA.incrementAndGet() <= 2) {
                return new RefundResult.Failed(RefundFailureCode.PROVIDER_REJECTED);
            }
            return new RefundResult.Succeeded("mrf_a_ok", req.amountMinor(), req.currency(), clock.instant());
        });

        // Attempt 1 at T0 -> fails, next at T0 + 1m
        assertThat(executor.processOne()).isTrue();
        RefundsRecord after1 = findRefundByPaymentId(payA);
        assertThat(after1.getStatus()).isEqualTo("PROCESSING");
        assertThat(after1.getAttemptCount()).isEqualTo(1);
        assertThat(after1.getNextAttemptAt()).isEqualTo(T0.plus(Duration.ofMinutes(1)));
        assertThat(after1.getLastFailureCode()).isEqualTo("PROVIDER_REJECTED");

        // Attempt 2 at T0 + 1m -> fails, next at T0 + 6m
        clock.advance(Duration.ofMinutes(1));
        assertThat(executor.processOne()).isTrue();
        assertThat(findRefundByPaymentId(payA).getNextAttemptAt()).isEqualTo(T0.plus(Duration.ofMinutes(6)));

        // Attempt 3 at T0 + 6m -> succeeds & writes 1 refund_completed event
        clock.advance(Duration.ofMinutes(5));
        assertThat(executor.processOne()).isTrue();
        RefundsRecord after3 = findRefundByPaymentId(payA);
        assertThat(after3.getStatus()).isEqualTo("SUCCEEDED");
        assertThat(after3.getSettlementMethod()).isEqualTo("PROVIDER");
        assertThat(after3.getProviderRefundId()).isEqualTo("mrf_a_ok");
        assertThat(after3.getCompletedAt()).isEqualTo(T0.plus(Duration.ofMinutes(6)));
        assertThat(countCompletedOutboxEvents(rfdA)).isEqualTo(1);

        // Case B: fail always -> 6 calls at 0s, 1m, 6m, 36m, 2h36m, 8h36m -> MANUAL_REVIEW
        clock.set(T0);
        String payB = "pay_fail_always";
        insertSucceededPayment(payB, "chk_fail_always", "mpt_fail_always", 20000L, "TWD");
        enqueueRefundCommand(payB, "chk_fail_always", "ord_fail_always", 20000L, "TWD", "OUT_OF_STOCK", null);
        outboxRelay.pollOnce();
        String rfdB = findRefundByPaymentId(payB).getRefundId();

        AtomicInteger callsB = new AtomicInteger();
        controllableGateway.onQuery(rfdB, q -> new RefundResult.NotFound());
        controllableGateway.onRefund(rfdB, req -> {
            callsB.incrementAndGet();
            return new RefundResult.Failed(RefundFailureCode.INSUFFICIENT_FUNDS);
        });

        List<Duration> cumulativeOffsets = List.of(
                Duration.ZERO,
                Duration.ofMinutes(1),
                Duration.ofMinutes(6),
                Duration.ofMinutes(36),
                Duration.ofHours(2).plusMinutes(36),
                Duration.ofHours(8).plusMinutes(36));

        for (int i = 0; i < cumulativeOffsets.size(); i++) {
            clock.set(T0.plus(cumulativeOffsets.get(i)));
            assertThat(executor.processOne()).isTrue();
            RefundsRecord current = findRefundByPaymentId(payB);
            assertThat(current.getAttemptCount()).isEqualTo(i + 1);
            if (i < cumulativeOffsets.size() - 1) {
                assertThat(current.getStatus()).isEqualTo("PROCESSING");
                assertThat(current.getNextAttemptAt()).isEqualTo(T0.plus(cumulativeOffsets.get(i + 1)));
            } else {
                assertThat(current.getStatus()).isEqualTo("MANUAL_REVIEW");
                assertThat(current.getAutoRetry()).isFalse();
                assertThat(current.getNextAttemptAt()).isNull();
                assertThat(current.getLastFailureCode()).isEqualTo("INSUFFICIENT_FUNDS");
            }
        }
        assertThat(callsB.get()).isEqualTo(6);
        assertThat(countCompletedOutboxEvents(rfdB)).isZero();
    }

    @Test
    void timeoutActuallyRefundedCompletesViaQueryWithSingleRefundCall() {
        String payId = "pay_timeout_ref";
        insertSucceededPayment(payId, "chk_timeout_ref", "mpt_timeout_ref", 15000L, "TWD");
        enqueueRefundCommand(payId, "chk_timeout_ref", "ord_timeout_ref", 15000L, "TWD", "LATE_PAYMENT", null);
        outboxRelay.pollOnce();
        String rfdId = findRefundByPaymentId(payId).getRefundId();

        AtomicInteger refundCalls = new AtomicInteger();
        controllableGateway.onRefund(rfdId, req -> {
            refundCalls.incrementAndGet();
            return new RefundResult.Indeterminate(IndeterminateReason.TIMEOUT);
        });
        controllableGateway.onQuery(rfdId, q -> new RefundResult.Succeeded(
                "mrf_already_done", 15000L, "TWD", T0.plusSeconds(1)));

        // 1st attempt: calls refund -> TIMEOUT -> scheduled +1m
        assertThat(executor.processOne()).isTrue();
        assertThat(findRefundByPaymentId(payId).getLastFailureCode()).isEqualTo("PROVIDER_INDETERMINATE");

        // 2nd attempt at +1m: queries first -> Succeeded -> NO 2nd refund call!
        clock.advance(Duration.ofMinutes(1));
        assertThat(executor.processOne()).isTrue();
        assertThat(findRefundByPaymentId(payId).getStatus()).isEqualTo("SUCCEEDED");
        assertThat(refundCalls.get()).isEqualTo(1);
        assertThat(countCompletedOutboxEvents(rfdId)).isEqualTo(1);
    }

    @Test
    void processingDecrementsAttemptCountToZeroYetStillQueriesFirstAndTimesOutAt24Hours() {
        // Case 1: Processing -> attempt_count returns to 0 -> next poll STILL queries first (only 1 refund call)
        String pay1 = "pay_proc_ok";
        insertSucceededPayment(pay1, "chk_proc_ok", "mpt_proc_ok", 10000L, "TWD");
        enqueueRefundCommand(pay1, "chk_proc_ok", "ord_proc_ok", 10000L, "TWD", "DUPLICATE_PAYMENT", null);
        outboxRelay.pollOnce();
        String rfd1 = findRefundByPaymentId(pay1).getRefundId();

        AtomicInteger refundCalls1 = new AtomicInteger();
        controllableGateway.onRefund(rfd1, req -> {
            refundCalls1.incrementAndGet();
            return new RefundResult.Processing("mrf_proc_1");
        });
        controllableGateway.onQuery(rfd1, q -> new RefundResult.Succeeded("mrf_proc_1", 10000L, "TWD", clock.instant()));

        assertThat(executor.processOne()).isTrue();
        RefundsRecord afterFirst = findRefundByPaymentId(pay1);
        assertThat(afterFirst.getStatus()).isEqualTo("PROCESSING");
        assertThat(afterFirst.getAttemptCount()).isEqualTo(0);
        assertThat(afterFirst.getProviderAcceptedAt()).isEqualTo(T0);
        assertThat(afterFirst.getNextAttemptAt()).isEqualTo(T0.plus(Duration.ofMinutes(10)));

        clock.advance(Duration.ofMinutes(10));
        assertThat(executor.processOne()).isTrue();
        assertThat(findRefundByPaymentId(pay1).getStatus()).isEqualTo("SUCCEEDED");
        assertThat(refundCalls1.get()).isEqualTo(1);

        // Case 2: Continuous Processing for 24h -> MANUAL_REVIEW (PENDING_TIMEOUT), only 1 refund call
        clock.set(T0);
        String pay2 = "pay_proc_24h";
        insertSucceededPayment(pay2, "chk_proc_24h", "mpt_proc_24h", 10000L, "TWD");
        enqueueRefundCommand(pay2, "chk_proc_24h", "ord_proc_24h", 10000L, "TWD", "ORDER_CANCELLED", null);
        outboxRelay.pollOnce();
        String rfd2 = findRefundByPaymentId(pay2).getRefundId();

        AtomicInteger refundCalls2 = new AtomicInteger();
        AtomicInteger queryCalls2 = new AtomicInteger();
        controllableGateway.onRefund(rfd2, req -> {
            refundCalls2.incrementAndGet();
            return new RefundResult.Processing("mrf_proc_2");
        });
        controllableGateway.onQuery(rfd2, q -> {
            queryCalls2.incrementAndGet();
            return new RefundResult.Processing("mrf_proc_2");
        });

        assertThat(executor.processOne()).isTrue();
        // Poll every 10 minutes up to 24h (144 intervals = 24h)
        for (int i = 1; i <= 144; i++) {
            clock.set(T0.plus(Duration.ofMinutes(10L * i)));
            assertThat(executor.processOne()).isTrue();
        }
        RefundsRecord after24h = findRefundByPaymentId(pay2);
        assertThat(after24h.getStatus()).isEqualTo("MANUAL_REVIEW");
        assertThat(after24h.getLastFailureCode()).isEqualTo("PENDING_TIMEOUT");
        assertThat(after24h.getAttemptCount()).isEqualTo(0);
        assertThat(refundCalls2.get()).isEqualTo(1);
        assertThat(queryCalls2.get()).isEqualTo(144);
    }

    @Test
    void queryIndeterminateDoesNotCallRefundAndAmountMismatchMovesToManualReview() {
        // Query returns Indeterminate -> must NOT call refund
        String payIndet = "pay_q_indet";
        insertSucceededPayment(payIndet, "chk_q_indet", "mpt_q_indet", 10000L, "TWD");
        enqueueRefundCommand(payIndet, "chk_q_indet", "ord_q_indet", 10000L, "TWD", "ORDER_CANCELLED", null);
        outboxRelay.pollOnce();
        String rfdIndet = findRefundByPaymentId(payIndet).getRefundId();

        AtomicInteger refundCalls = new AtomicInteger();
        controllableGateway.onRefund(rfdIndet, req -> {
            refundCalls.incrementAndGet();
            return new RefundResult.Failed(RefundFailureCode.PROVIDER_REJECTED);
        });
        controllableGateway.onQuery(rfdIndet, q -> new RefundResult.Indeterminate(IndeterminateReason.CONNECTION));

        assertThat(executor.processOne()).isTrue();
        assertThat(refundCalls.get()).isEqualTo(1);

        clock.advance(Duration.ofMinutes(1));
        assertThat(executor.processOne()).isTrue();
        assertThat(refundCalls.get()).isEqualTo(1); // query was Indeterminate -> did NOT call refund!
        assertThat(findRefundByPaymentId(payIndet).getLastFailureCode()).isEqualTo("PROVIDER_INDETERMINATE");

        // Amount mismatch -> immediate MANUAL_REVIEW (AMOUNT_MISMATCH)
        String payMismatch = "pay_mismatch";
        insertSucceededPayment(payMismatch, "chk_mismatch", "mpt_mismatch", 10000L, "TWD");
        enqueueRefundCommand(payMismatch, "chk_mismatch", "ord_mismatch", 10000L, "TWD", "ORDER_CANCELLED", null);
        outboxRelay.pollOnce();
        String rfdMismatch = findRefundByPaymentId(payMismatch).getRefundId();

        controllableGateway.onRefund(rfdMismatch, req -> new RefundResult.Succeeded(
                "mrf_mismatch", 9900L, "TWD", clock.instant()));

        assertThat(executor.processOne()).isTrue();
        RefundsRecord mismatched = findRefundByPaymentId(payMismatch);
        assertThat(mismatched.getStatus()).isEqualTo("MANUAL_REVIEW");
        assertThat(mismatched.getLastFailureCode()).isEqualTo("AMOUNT_MISMATCH");
        assertThat(countCompletedOutboxEvents(rfdMismatch)).isZero();
    }

    @Test
    void leaseExpiryBlocksTakeoverBeforeTwoMinutesAllowsTakeoverAtTwoMinutesAndChecksLeaseBeforeSendOnBothPaths() {
        // 1. Pre-send lease check on FIRST SEND (PENDING -> DIRECT_REFUND)
        String payFirst = "pay_lease_first";
        insertSucceededPayment(payFirst, "chk_lease_first", "mpt_lease_first", 10000L, "TWD");
        enqueueRefundCommand(payFirst, "chk_lease_first", "ord_lease_first", 10000L, "TWD", "ORDER_CANCELLED", null);
        outboxRelay.pollOnce();
        String rfdFirst = findRefundByPaymentId(payFirst).getRefundId();

        AtomicInteger firstRefundCalls = new AtomicInteger();
        controllableGateway.onRefund(rfdFirst, req -> {
            firstRefundCalls.incrementAndGet();
            return new RefundResult.Succeeded("mrf_should_not_run", 10000L, "TWD", clock.instant());
        });

        ClaimedRefund claimedFirst = executor.claimNext().orElseThrow();
        assertThat(claimedFirst.mode()).isEqualTo(ClaimMode.DIRECT_REFUND);

        // Before 2m: another worker cannot claim
        clock.set(T0.plusSeconds(119));
        assertThat(executor.claimNext()).isEmpty();

        // At 2m: lease expired -> old worker abandons BEFORE calling refund!
        clock.set(T0.plus(Duration.ofMinutes(2)));
        double leaseLostBefore = meterRegistry.get(PaymentRefundMetrics.REFUNDS_TOTAL)
                .tag("result", "lease_lost").counter().count();
        executor.processClaimed(claimedFirst);
        assertThat(firstRefundCalls.get()).isZero();
        assertThat(meterRegistry.get(PaymentRefundMetrics.REFUNDS_TOTAL)
                .tag("result", "lease_lost").counter().count()).isEqualTo(leaseLostBefore + 1.0);

        // New worker can now take over with a fresh lease_token
        ClaimedRefund takeover = executor.claimNext().orElseThrow();
        assertThat(takeover.refundId()).isEqualTo(rfdFirst);
        assertThat(takeover.leaseToken()).isNotEqualTo(claimedFirst.leaseToken());
        assertThat(takeover.mode()).isEqualTo(ClaimMode.QUERY_THEN_REFUND);

        // 2. Pre-send lease check on RETRY PATH (after queryRefund returns NotFound)
        AtomicInteger retryRefundCalls = new AtomicInteger();
        controllableGateway.onQuery(rfdFirst, q -> {
            // Simulate worker pause during/after queryRefund until lease expires
            clock.set(takeover.leaseUntil());
            return new RefundResult.NotFound();
        });
        controllableGateway.onRefund(rfdFirst, req -> {
            retryRefundCalls.incrementAndGet();
            return new RefundResult.Succeeded("mrf_should_not_run_2", 10000L, "TWD", clock.instant());
        });

        executor.processClaimed(takeover);
        assertThat(retryRefundCalls.get()).isZero();
    }

    @Test
    void staleWorkerCannotOverwriteFailureAfterTakeoverWhileSuccessAlwaysWins() {
        // Order A: old worker reports Failure, new worker reports Succeeded -> SUCCEEDED (1 event)
        // Order B: old worker reports Succeeded, new worker reports Failure -> SUCCEEDED (1 event)
        for (boolean oldSucceeds : new boolean[]{false, true}) {
            String suffix = oldSucceeds ? "old_wins" : "new_wins";
            String payId = "pay_race_" + suffix;
            insertSucceededPayment(payId, "chk_race_" + suffix, "mpt_race_" + suffix, 10000L, "TWD");
            enqueueRefundCommand(payId, "chk_race_" + suffix, "ord_race_" + suffix, 10000L, "TWD", "ORDER_CANCELLED", null);
            outboxRelay.pollOnce();
            String rfdId = findRefundByPaymentId(payId).getRefundId();

            ClaimedRefund oldClaim = executor.claimNext().orElseThrow();
            clock.advance(Duration.ofMinutes(2));
            ClaimedRefund newClaim = executor.claimNext().orElseThrow();
            assertThat(newClaim.leaseToken()).isNotEqualTo(oldClaim.leaseToken());

            if (oldSucceeds) {
                stateService.recordOutcome(oldClaim, new RefundResult.Succeeded("mrf_" + suffix, 10000L, "TWD", clock.instant()));
                stateService.recordOutcome(newClaim, new RefundResult.Failed(RefundFailureCode.PROVIDER_REJECTED));
            } else {
                stateService.recordOutcome(oldClaim, new RefundResult.Failed(RefundFailureCode.PROVIDER_REJECTED));
                // Old worker's failure was ignored by lease fencing; status is still PROCESSING with newClaim's lease.
                assertThat(findRefundByPaymentId(payId).getLeaseToken()).isEqualTo(newClaim.leaseToken());
                stateService.recordOutcome(newClaim, new RefundResult.Succeeded("mrf_" + suffix, 10000L, "TWD", clock.instant()));
            }

            assertThat(findRefundByPaymentId(payId).getStatus()).isEqualTo("SUCCEEDED");
            assertThat(countCompletedOutboxEvents(rfdId)).isEqualTo(1);
        }
    }

    @Test
    void twentyWorkersClaimPendingRefundsWithoutDuplicates() throws Exception {
        Set<String> expectedRefundIds = ConcurrentHashMap.newKeySet();
        for (int i = 0; i < 10; i++) {
            String payId = "pay_pool_" + i;
            insertSucceededPayment(payId, "chk_pool_" + i, "mpt_pool_" + i, 10000L, "TWD");
            enqueueRefundCommand(payId, "chk_pool_" + i, "ord_pool_" + i, 10000L, "TWD", "ORDER_CANCELLED", null);
        }
        outboxRelay.pollOnce();
        for (int i = 0; i < 10; i++) {
            expectedRefundIds.add(findRefundByPaymentId("pay_pool_" + i).getRefundId());
        }

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(20);
        List<String> claimedIds = new ArrayList<>();
        try {
            List<Future<Optional<ClaimedRefund>>> futures = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                futures.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return executor.claimNext();
                }));
            }
            start.countDown();
            for (Future<Optional<ClaimedRefund>> f : futures) {
                f.get(15, TimeUnit.SECONDS).ifPresent(c -> claimedIds.add(c.refundId()));
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(claimedIds).hasSize(10);
        assertThat(claimedIds.stream().collect(Collectors.toSet())).containsExactlyInAnyOrderElementsOf(expectedRefundIds);
    }

    @Test
    void sixConsecutiveCrashesTriggerQueryOnlyTakeoverWithoutSeventhRefundCall() {
        // Case A: 6 crashes, 6th actually refunded at provider -> 7th takeover queries and completes
        String payA = "pay_crash6_ok";
        insertSucceededPayment(payA, "chk_crash6_ok", "mpt_crash6_ok", 10000L, "TWD");
        enqueueRefundCommand(payA, "chk_crash6_ok", "ord_crash6_ok", 10000L, "TWD", "ORDER_CANCELLED", null);
        outboxRelay.pollOnce();
        String rfdA = findRefundByPaymentId(payA).getRefundId();

        for (int i = 0; i < 6; i++) {
            ClaimedRefund c = executor.claimNext().orElseThrow();
            assertThat(c.refundId()).isEqualTo(rfdA);
            clock.advance(Duration.ofMinutes(2));
        }
        assertThat(findRefundByPaymentId(payA).getAttemptCount()).isEqualTo(6);

        AtomicInteger refundCallsA = new AtomicInteger();
        controllableGateway.onQuery(rfdA, q -> new RefundResult.Succeeded("mrf_crash6_ok", 10000L, "TWD", clock.instant()));
        controllableGateway.onRefund(rfdA, req -> {
            refundCallsA.incrementAndGet();
            return new RefundResult.Succeeded("mrf_should_not", 10000L, "TWD", clock.instant());
        });

        ClaimedRefund takeoverA = executor.claimNext().orElseThrow();
        assertThat(takeoverA.mode()).isEqualTo(ClaimMode.QUERY_ONLY);
        assertThat(findRefundByPaymentId(payA).getAttemptCount()).isEqualTo(6); // NOT incremented to 7
        executor.processClaimed(takeoverA);
        assertThat(refundCallsA.get()).isZero();
        assertThat(findRefundByPaymentId(payA).getStatus()).isEqualTo("SUCCEEDED");
        assertThat(countCompletedOutboxEvents(rfdA)).isEqualTo(1);

        // Case B: 6 crashes, none reached provider -> 7th takeover queries NotFound -> MANUAL_REVIEW (NOT_PROCESSED)
        String payB = "pay_crash6_nf";
        insertSucceededPayment(payB, "chk_crash6_nf", "mpt_crash6_nf", 10000L, "TWD");
        enqueueRefundCommand(payB, "chk_crash6_nf", "ord_crash6_nf", 10000L, "TWD", "ORDER_CANCELLED", null);
        outboxRelay.pollOnce();
        String rfdB = findRefundByPaymentId(payB).getRefundId();

        for (int i = 0; i < 6; i++) {
            ClaimedRefund c = executor.claimNext().orElseThrow();
            assertThat(c.refundId()).isEqualTo(rfdB);
            clock.advance(Duration.ofMinutes(2));
        }
        AtomicInteger refundCallsB = new AtomicInteger();
        controllableGateway.onQuery(rfdB, q -> new RefundResult.NotFound());
        controllableGateway.onRefund(rfdB, req -> {
            refundCallsB.incrementAndGet();
            return new RefundResult.Failed(RefundFailureCode.PROVIDER_REJECTED);
        });

        ClaimedRefund takeoverB = executor.claimNext().orElseThrow();
        assertThat(takeoverB.mode()).isEqualTo(ClaimMode.QUERY_ONLY);
        executor.processClaimed(takeoverB);
        assertThat(refundCallsB.get()).isZero();
        RefundsRecord finalB = findRefundByPaymentId(payB);
        assertThat(finalB.getStatus()).isEqualTo("MANUAL_REVIEW");
        assertThat(finalB.getLastFailureCode()).isEqualTo("NOT_PROCESSED");
    }

    @Test
    void postSuccessAnomaliesFlagReviewReasonWithoutChangingStatusOrEmittingSecondEvent() {
        // 1. Provider success after MANUAL settlement -> PROVIDER_SUCCESS_AFTER_MANUAL
        String payManual = "pay_post_manual";
        insertSucceededPayment(payManual, "chk_post_manual", "mpt_post_manual", 10000L, "TWD");
        enqueueRefundCommand(payManual, "chk_post_manual", "ord_post_manual", 10000L, "TWD", "ORDER_CANCELLED", null);
        outboxRelay.pollOnce();
        String rfdManual = findRefundByPaymentId(payManual).getRefundId();

        ClaimedRefund claim1 = executor.claimNext().orElseThrow();
        // Simulate manual settlement in DB
        dsl.update(REFUNDS)
                .set(REFUNDS.STATUS, "SUCCEEDED")
                .setNull(REFUNDS.NEXT_ATTEMPT_AT)
                .setNull(REFUNDS.LEASE_TOKEN)
                .set(REFUNDS.SETTLEMENT_METHOD, "MANUAL")
                .set(REFUNDS.EXTERNAL_REFERENCE_NO, "BANK-0001")
                .set(REFUNDS.MANUAL_REASON, "Settled via bank transfer")
                .set(REFUNDS.SETTLED_BY, "staff_super")
                .set(REFUNDS.COMPLETED_AT, T0)
                .set(REFUNDS.UPDATED_AT, T0)
                .where(REFUNDS.REFUND_ID.eq(rfdManual))
                .execute();

        stateService.recordOutcome(claim1, new RefundResult.Succeeded("mrf_late_prov", 10000L, "TWD", T0));
        RefundsRecord rec1 = findRefundByPaymentId(payManual);
        assertThat(rec1.getStatus()).isEqualTo("SUCCEEDED");
        assertThat(rec1.getReviewReason()).isEqualTo("PROVIDER_SUCCESS_AFTER_MANUAL");
        assertThat(countCompletedOutboxEvents(rfdManual)).isZero();

        // 2. Stale executor reporting Failed after SUCCEEDED must record lease_lost and NOT flag FAILED_AFTER_SUCCESS
        String payProv = "pay_post_prov";
        insertSucceededPayment(payProv, "chk_post_prov", "mpt_post_prov", 10000L, "TWD");
        enqueueRefundCommand(payProv, "chk_post_prov", "ord_post_prov", 10000L, "TWD", "ORDER_CANCELLED", null);
        outboxRelay.pollOnce();
        String rfdProv = findRefundByPaymentId(payProv).getRefundId();

        ClaimedRefund claim2 = executor.claimNext().orElseThrow();
        stateService.recordOutcome(claim2, new RefundResult.Succeeded("mrf_prov_ok", 10000L, "TWD", T0));
        assertThat(countCompletedOutboxEvents(rfdProv)).isEqualTo(1);

        double leaseLostBefore = meterRegistry.get(PaymentRefundMetrics.REFUNDS_TOTAL)
                .tag("result", "lease_lost").counter().count();
        stateService.recordOutcome(claim2, new RefundResult.Failed(RefundFailureCode.PROVIDER_REJECTED));
        RefundsRecord afterStaleFailure = findRefundByPaymentId(payProv);
        assertThat(afterStaleFailure.getStatus()).isEqualTo("SUCCEEDED");
        assertThat(afterStaleFailure.getReviewReason()).isNull();
        assertThat(meterRegistry.get(PaymentRefundMetrics.REFUNDS_TOTAL)
                .tag("result", "lease_lost").counter().count()).isEqualTo(leaseLostBefore + 1.0);
        assertThat(countCompletedOutboxEvents(rfdProv)).isEqualTo(1);

        // 3. Dedicated webhook entry point (PAY6) flags FAILED_AFTER_SUCCESS without changing status or emitting a 2nd event
        stateService.recordProviderFailureNotification(rfdProv, "PROVIDER_REJECTED");
        RefundsRecord afterWebhookFailure = findRefundByPaymentId(payProv);
        assertThat(afterWebhookFailure.getStatus()).isEqualTo("SUCCEEDED");
        assertThat(afterWebhookFailure.getReviewReason()).isEqualTo("FAILED_AFTER_SUCCESS");
        assertThat(countCompletedOutboxEvents(rfdProv)).isEqualTo(1);
    }

    @Test
    void processingThenIndeterminateQueryThenProcessingPreservesFirstAcceptedAtFor24HourTimeout() {
        // Test A: T0 accepted -> T0+10m Indeterminate (retry +1m) -> T0+11m Processing ->
        // at T0+24h-1ms STILL PROCESSING (provider_accepted_at was NOT reset by scheduleRetry)
        String payBefore = "pay_p24_before";
        insertSucceededPayment(payBefore, "chk_p24_before", "mpt_p24_before", 10000L, "TWD");
        enqueueRefundCommand(payBefore, "chk_p24_before", "ord_p24_before", 10000L, "TWD", "ORDER_CANCELLED", null);
        outboxRelay.pollOnce();
        String rfdBefore = findRefundByPaymentId(payBefore).getRefundId();

        AtomicInteger queryStepA = new AtomicInteger();
        controllableGateway.onRefund(rfdBefore, req -> new RefundResult.Processing("mrf_p24_a"));
        controllableGateway.onQuery(rfdBefore, q -> {
            if (queryStepA.incrementAndGet() == 1) {
                return new RefundResult.Indeterminate(IndeterminateReason.TIMEOUT);
            }
            return new RefundResult.Processing("mrf_p24_a");
        });

        // T0: Processing -> provider_accepted_at = T0
        assertThat(executor.processOne()).isTrue();
        assertThat(findRefundByPaymentId(payBefore).getProviderAcceptedAt()).isEqualTo(T0);

        // T0 + 10m: Indeterminate -> scheduleRetry(+1m) MUST keep provider_accepted_at = T0
        clock.set(T0.plus(Duration.ofMinutes(10)));
        assertThat(executor.processOne()).isTrue();
        RefundsRecord afterIndet = findRefundByPaymentId(payBefore);
        assertThat(afterIndet.getStatus()).isEqualTo("PROCESSING");
        assertThat(afterIndet.getProviderAcceptedAt()).isEqualTo(T0);
        assertThat(afterIndet.getNextAttemptAt()).isEqualTo(T0.plus(Duration.ofMinutes(11)));

        // T0 + 11m: Processing again -> provider_accepted_at still T0
        clock.set(T0.plus(Duration.ofMinutes(11)));
        assertThat(executor.processOne()).isTrue();
        assertThat(findRefundByPaymentId(payBefore).getProviderAcceptedAt()).isEqualTo(T0);

        // Fast-forward to T0 + 24h - 1ms (1ms before 24h from FIRST acceptance T0): must STILL be PROCESSING
        Instant oneMsBefore24h = T0.plus(Duration.ofHours(24)).minusMillis(1);
        clock.set(oneMsBefore24h);
        assertThat(executor.processOne()).isTrue();
        RefundsRecord atMinus1Ms = findRefundByPaymentId(payBefore);
        assertThat(atMinus1Ms.getStatus()).isEqualTo("PROCESSING");
        assertThat(atMinus1Ms.getProviderAcceptedAt()).isEqualTo(T0);

        // Test B: Same sequence, checked at exact T0 + 24h -> transitions to MANUAL_REVIEW (PENDING_TIMEOUT)
        clock.set(T0);
        String payExact = "pay_p24_exact";
        insertSucceededPayment(payExact, "chk_p24_exact", "mpt_p24_exact", 10000L, "TWD");
        enqueueRefundCommand(payExact, "chk_p24_exact", "ord_p24_exact", 10000L, "TWD", "ORDER_CANCELLED", null);
        outboxRelay.pollOnce();
        String rfdExact = findRefundByPaymentId(payExact).getRefundId();

        AtomicInteger queryStepB = new AtomicInteger();
        controllableGateway.onRefund(rfdExact, req -> new RefundResult.Processing("mrf_p24_b"));
        controllableGateway.onQuery(rfdExact, q -> {
            if (queryStepB.incrementAndGet() == 1) {
                return new RefundResult.Indeterminate(IndeterminateReason.TIMEOUT);
            }
            return new RefundResult.Processing("mrf_p24_b");
        });

        // T0: Processing -> T0+10m: Indeterminate -> T0+11m: Processing -> T0+24h: PENDING_TIMEOUT
        assertThat(executor.processOne()).isTrue();
        clock.set(T0.plus(Duration.ofMinutes(10)));
        assertThat(executor.processOne()).isTrue();
        clock.set(T0.plus(Duration.ofMinutes(11)));
        assertThat(executor.processOne()).isTrue();
        assertThat(findRefundByPaymentId(payExact).getProviderAcceptedAt()).isEqualTo(T0);

        // Clear payBefore from queue so payExact is claimed cleanly at exact T0 + 24h
        dsl.update(REFUNDS)
                .set(REFUNDS.NEXT_ATTEMPT_AT, T0.plus(Duration.ofHours(30)))
                .where(REFUNDS.REFUND_ID.eq(rfdBefore))
                .execute();

        clock.set(T0.plus(Duration.ofHours(24)));
        assertThat(executor.processOne()).isTrue();
        RefundsRecord atExact24h = findRefundByPaymentId(payExact);
        assertThat(atExact24h.getStatus()).isEqualTo("MANUAL_REVIEW");
        assertThat(atExact24h.getLastFailureCode()).isEqualTo("PENDING_TIMEOUT");
        assertThat(atExact24h.getProviderAcceptedAt()).isEqualTo(T0);
    }

    @Test
    void adminRetryAutoRetryFalseCoversSuccessFailureCrashTakeoverAndProcessing() {
        // 1. Admin retry succeeds: queries first, sends refund once -> SUCCEEDED + 1 event
        String payOk = "pay_adm_ok";
        String rfdOk = seedAdminRetryRefund(payOk, "chk_adm_ok", "mpt_adm_ok");
        AtomicInteger queryOk = new AtomicInteger();
        AtomicInteger refundOk = new AtomicInteger();
        controllableGateway.onQuery(rfdOk, q -> {
            queryOk.incrementAndGet();
            return new RefundResult.NotFound();
        });
        controllableGateway.onRefund(rfdOk, req -> {
            refundOk.incrementAndGet();
            return new RefundResult.Succeeded("mrf_adm_ok", req.amountMinor(), req.currency(), T0);
        });
        assertThat(executor.processOne()).isTrue();
        assertThat(queryOk.get()).isEqualTo(1);
        assertThat(refundOk.get()).isEqualTo(1);
        assertThat(findRefundByPaymentId(payOk).getStatus()).isEqualTo("SUCCEEDED");
        assertThat(countCompletedOutboxEvents(rfdOk)).isEqualTo(1);

        // 2. Admin retry fails: goes straight back to MANUAL_REVIEW after 1 send (no auto-retry)
        String payFail = "pay_adm_fail";
        String rfdFail = seedAdminRetryRefund(payFail, "chk_adm_fail", "mpt_adm_fail");
        AtomicInteger refundFail = new AtomicInteger();
        controllableGateway.onQuery(rfdFail, q -> new RefundResult.NotFound());
        controllableGateway.onRefund(rfdFail, req -> {
            refundFail.incrementAndGet();
            return new RefundResult.Failed(RefundFailureCode.PROVIDER_REJECTED);
        });
        assertThat(executor.processOne()).isTrue();
        assertThat(refundFail.get()).isEqualTo(1);
        RefundsRecord afterFail = findRefundByPaymentId(payFail);
        assertThat(afterFail.getStatus()).isEqualTo("MANUAL_REVIEW");
        assertThat(afterFail.getAutoRetry()).isFalse();
        assertThat(afterFail.getNextAttemptAt()).isNull();
        assertThat(afterFail.getLastFailureCode()).isEqualTo("PROVIDER_REJECTED");

        // 3. Admin retry crashes mid-flight -> takeover is QUERY_ONLY (never sends a 2nd refund)
        String payCrash = "pay_adm_crash";
        String rfdCrash = seedAdminRetryRefund(payCrash, "chk_adm_crash", "mpt_adm_crash");
        ClaimedRefund crashedClaim = executor.claimNext().orElseThrow();
        assertThat(crashedClaim.refundId()).isEqualTo(rfdCrash);
        assertThat(crashedClaim.mode()).isEqualTo(ClaimMode.QUERY_THEN_REFUND);

        // Lease expires after 2m -> takeover must be QUERY_ONLY
        clock.advance(Duration.ofMinutes(2));
        AtomicInteger refundCrash = new AtomicInteger();
        controllableGateway.onQuery(rfdCrash, q -> new RefundResult.NotFound());
        controllableGateway.onRefund(rfdCrash, req -> {
            refundCrash.incrementAndGet();
            return new RefundResult.Succeeded("mrf_should_not", 10000L, "TWD", clock.instant());
        });
        ClaimedRefund takeover = executor.claimNext().orElseThrow();
        assertThat(takeover.refundId()).isEqualTo(rfdCrash);
        assertThat(takeover.mode()).isEqualTo(ClaimMode.QUERY_ONLY);
        executor.processClaimed(takeover);
        assertThat(refundCrash.get()).isZero();
        RefundsRecord afterCrash = findRefundByPaymentId(payCrash);
        assertThat(afterCrash.getStatus()).isEqualTo("MANUAL_REVIEW");
        assertThat(afterCrash.getLastFailureCode()).isEqualTo("NOT_PROCESSED");

        // 4. Admin retry returns Processing -> subsequent poll is QUERY_ONLY (no 2nd refund even on Failed)
        clock.set(T0);
        String payProc = "pay_adm_proc";
        String rfdProc = seedAdminRetryRefund(payProc, "chk_adm_proc", "mpt_adm_proc");
        AtomicInteger refundProc = new AtomicInteger();
        AtomicInteger queryProc = new AtomicInteger();
        controllableGateway.onQuery(rfdProc, q -> {
            if (queryProc.incrementAndGet() == 1) {
                return new RefundResult.NotFound();
            }
            return new RefundResult.Failed(RefundFailureCode.PROVIDER_REJECTED);
        });
        controllableGateway.onRefund(rfdProc, req -> {
            refundProc.incrementAndGet();
            return new RefundResult.Processing("mrf_adm_proc");
        });

        assertThat(executor.processOne()).isTrue();
        assertThat(refundProc.get()).isEqualTo(1);
        assertThat(findRefundByPaymentId(payProc).getStatus()).isEqualTo("PROCESSING");

        clock.advance(Duration.ofMinutes(10));
        ClaimedRefund pollClaim = executor.claimNext().orElseThrow();
        assertThat(pollClaim.mode()).isEqualTo(ClaimMode.QUERY_ONLY);
        executor.processClaimed(pollClaim);
        assertThat(refundProc.get()).isEqualTo(1); // still 1, never sent again!
        assertThat(findRefundByPaymentId(payProc).getStatus()).isEqualTo("MANUAL_REVIEW");
    }

    @Test
    void backlogMetricsReportExactManualReviewDeltaAndOldestNonManualRefundAge() {
        metrics.sample();
        double manualBefore = meterRegistry.get(PaymentRefundMetrics.REFUNDS_MANUAL_REVIEW).gauge().value();
        assertThat(meterRegistry.get(PaymentRefundMetrics.OLDEST_REFUND_SECONDS).gauge().value()).isEqualTo(0.0);

        // Seed 2 MANUAL_REVIEW refunds created 5 hours ago (older than unfinished ones, must be excluded from oldest age)
        for (int i = 1; i <= 2; i++) {
            String payId = "pay_bm_mr_" + i;
            insertSucceededPayment(payId, "chk_bm_mr_" + i, "mpt_bm_mr_" + i, 10000L, "TWD");
            String rfdId = "rfd_bm_mr_" + i;
            Instant fiveHoursAgo = T0.minus(Duration.ofHours(5));
            insertPendingRefundAt(rfdId, payId, "chk_bm_mr_" + i, "ord_bm_mr_" + i, fiveHoursAgo);
            dsl.update(REFUNDS)
                    .set(REFUNDS.STATUS, "PROCESSING")
                    .set(REFUNDS.ATTEMPT_COUNT, 6)
                    .set(REFUNDS.NEXT_ATTEMPT_AT, fiveHoursAgo.plusSeconds(120))
                    .set(REFUNDS.UPDATED_AT, fiveHoursAgo)
                    .where(REFUNDS.REFUND_ID.eq(rfdId))
                    .execute();
            dsl.update(REFUNDS)
                    .set(REFUNDS.STATUS, "MANUAL_REVIEW")
                    .set(REFUNDS.AUTO_RETRY, false)
                    .setNull(REFUNDS.NEXT_ATTEMPT_AT)
                    .setNull(REFUNDS.LEASE_TOKEN)
                    .set(REFUNDS.LAST_FAILURE_CODE, "PROVIDER_REJECTED")
                    .set(REFUNDS.UPDATED_AT, fiveHoursAgo)
                    .where(REFUNDS.REFUND_ID.eq(rfdId))
                    .execute();
        }

        // Seed 1 PENDING refund created 120s ago and 1 PROCESSING refund created 30s ago
        insertSucceededPayment("pay_bm_old", "chk_bm_old", "mpt_bm_old", 10000L, "TWD");
        insertPendingRefundAt("rfd_bm_old", "pay_bm_old", "chk_bm_old", "ord_bm_old", T0.minusSeconds(120));

        insertSucceededPayment("pay_bm_new", "chk_bm_new", "mpt_bm_new", 10000L, "TWD");
        insertPendingRefundAt("rfd_bm_new", "pay_bm_new", "chk_bm_new", "ord_bm_new", T0.minusSeconds(30));
        dsl.update(REFUNDS)
                .set(REFUNDS.STATUS, "PROCESSING")
                .set(REFUNDS.ATTEMPT_COUNT, 1)
                .set(REFUNDS.NEXT_ATTEMPT_AT, T0.plusSeconds(60))
                .set(REFUNDS.UPDATED_AT, T0.minusSeconds(30))
                .where(REFUNDS.REFUND_ID.eq("rfd_bm_new"))
                .execute();

        metrics.sample();
        assertThat(meterRegistry.get(PaymentRefundMetrics.REFUNDS_MANUAL_REVIEW).gauge().value())
                .isEqualTo(manualBefore + 2.0);
        assertThat(meterRegistry.get(PaymentRefundMetrics.OLDEST_REFUND_SECONDS).gauge().value())
                .isEqualTo(120.0);
    }

    private String seedAdminRetryRefund(String paymentId, String checkoutId, String providerTxId) {
        insertSucceededPayment(paymentId, checkoutId, providerTxId, 10000L, "TWD");
        String refundId = "rfd_" + paymentId;
        insertPendingRefundAt(refundId, paymentId, checkoutId, "ord_" + paymentId, T0);
        // Advance PENDING -> PROCESSING -> MANUAL_REVIEW -> PROCESSING (admin retry: auto_retry=false, lease_token=null)
        dsl.update(REFUNDS)
                .set(REFUNDS.STATUS, "PROCESSING")
                .set(REFUNDS.ATTEMPT_COUNT, 6)
                .set(REFUNDS.NEXT_ATTEMPT_AT, T0.plusSeconds(120))
                .set(REFUNDS.UPDATED_AT, T0)
                .where(REFUNDS.REFUND_ID.eq(refundId))
                .execute();
        dsl.update(REFUNDS)
                .set(REFUNDS.STATUS, "MANUAL_REVIEW")
                .set(REFUNDS.AUTO_RETRY, false)
                .setNull(REFUNDS.NEXT_ATTEMPT_AT)
                .setNull(REFUNDS.LEASE_TOKEN)
                .set(REFUNDS.LAST_FAILURE_CODE, "PROVIDER_REJECTED")
                .set(REFUNDS.UPDATED_AT, T0)
                .where(REFUNDS.REFUND_ID.eq(refundId))
                .execute();
        dsl.update(REFUNDS)
                .set(REFUNDS.STATUS, "PROCESSING")
                .set(REFUNDS.AUTO_RETRY, false)
                .setNull(REFUNDS.LEASE_TOKEN)
                .setNull(REFUNDS.PROVIDER_ACCEPTED_AT)
                .set(REFUNDS.NEXT_ATTEMPT_AT, clock.instant().truncatedTo(ChronoUnit.MICROS))
                .set(REFUNDS.UPDATED_AT, clock.instant().truncatedTo(ChronoUnit.MICROS))
                .where(REFUNDS.REFUND_ID.eq(refundId))
                .execute();
        return refundId;
    }

    private void insertPendingRefundAt(
            String refundId, String paymentId, String checkoutId, String orderId, Instant createdAt) {
        dsl.insertInto(REFUNDS)
                .set(REFUNDS.REFUND_ID, refundId)
                .set(REFUNDS.PAYMENT_ID, paymentId)
                .set(REFUNDS.CHECKOUT_ID, checkoutId)
                .set(REFUNDS.ORDER_ID, orderId)
                .set(REFUNDS.PROVIDER, "mock")
                .set(REFUNDS.AMOUNT_MINOR, 10000L)
                .set(REFUNDS.CURRENCY, "TWD")
                .set(REFUNDS.REASON_CODE, "ORDER_CANCELLED")
                .set(REFUNDS.STATUS, "PENDING")
                .set(REFUNDS.ATTEMPT_COUNT, 0)
                .set(REFUNDS.AUTO_RETRY, true)
                .set(REFUNDS.NEXT_ATTEMPT_AT, createdAt)
                .set(REFUNDS.CREATED_AT, createdAt)
                .set(REFUNDS.UPDATED_AT, createdAt)
                .execute();
    }

    private void insertPendingPayment(String paymentId, String checkoutId, long amountMinor, String currency) {
        dsl.insertInto(PAYMENTS)
                .set(PAYMENTS.PAYMENT_ID, paymentId)
                .set(PAYMENTS.CHECKOUT_ID, checkoutId)
                .set(PAYMENTS.BUYER_ID, "buyer_test")
                .set(PAYMENTS.IDEMPOTENCY_KEY, "key_" + paymentId)
                .set(PAYMENTS.CONTENT_HASH, HASH_A)
                .set(PAYMENTS.PROVIDER, "mock")
                .set(PAYMENTS.AMOUNT_MINOR, amountMinor)
                .set(PAYMENTS.CURRENCY, currency)
                .set(PAYMENTS.PAYMENT_DEADLINE_AT, T0.plusSeconds(900))
                .set(PAYMENTS.STATUS, "PENDING")
                .set(PAYMENTS.QUERY_COUNT, 0)
                .set(PAYMENTS.NEXT_QUERY_AT, T0.plusSeconds(60))
                .set(PAYMENTS.CREATED_AT, T0)
                .set(PAYMENTS.UPDATED_AT, T0)
                .execute();
    }

    private void insertSucceededPayment(
            String paymentId, String checkoutId, String providerTxId, long amountMinor, String currency) {
        insertPendingPayment(paymentId, checkoutId, amountMinor, currency);
        dsl.update(PAYMENTS)
                .set(PAYMENTS.STATUS, "SUCCEEDED")
                .set(PAYMENTS.PROVIDER_TRANSACTION_ID, providerTxId)
                .set(PAYMENTS.PROVIDER_PROCESSED_AT, T0)
                .set(PAYMENTS.FIRST_CONFIRMED_AT, T0)
                .setNull(PAYMENTS.NEXT_QUERY_AT)
                .set(PAYMENTS.UPDATED_AT, T0)
                .where(PAYMENTS.PAYMENT_ID.eq(paymentId))
                .execute();
    }

    private UUID enqueueRefundCommand(
            String paymentId, String checkoutId, String orderId, long amountMinor,
            String currency, String reasonCode, UUID explicitEventId) {
        UUID eventId = explicitEventId != null ? explicitEventId : new UuidV7Generator(clock).generate();
        EventEnvelope<RefundRequestCommand> env = buildRefundCommand(
                eventId, paymentId, checkoutId, orderId, amountMinor, currency, reasonCode);
        txTemplate.executeWithoutResult(tx -> outboxWriter.write(EventTopics.PAYMENT_COMMANDS_V1, env));
        return eventId;
    }

    private EventEnvelope<RefundRequestCommand> buildRefundCommand(
            UUID eventId, String paymentId, String checkoutId, String orderId,
            long amountMinor, String currency, String reasonCode) {
        return EventEnvelope.<RefundRequestCommand>builder()
                .eventId(eventId)
                .eventType(RefundEventContracts.REQUEST_REFUND_EVENT_TYPE)
                .schemaVersion(1)
                .source("mercato/ordering")
                .occurredAt(clock.instant().truncatedTo(ChronoUnit.MICROS))
                .aggregateType("payment")
                .aggregateId(paymentId)
                .aggregateVersion(1L)
                .partitionKey(checkoutId)
                .checkoutId(checkoutId)
                .idempotencyKey(paymentId + ":refund")
                .correlationId("corr_" + paymentId)
                .data(new RefundRequestCommand(checkoutId, orderId, paymentId, amountMinor, currency, reasonCode))
                .build();
    }

    private RefundsRecord findRefundByPaymentId(String paymentId) {
        return dsl.selectFrom(REFUNDS).where(REFUNDS.PAYMENT_ID.eq(paymentId)).fetchOne();
    }

    private int countCompletedOutboxEvents(String refundId) {
        Integer count = namedJdbc.queryForObject(
                """
                SELECT count(*) FROM mercato_outbox.outbox_events
                WHERE topic = :topic
                  AND event_type = :eventType
                  AND aggregate_id = :refundId
                """,
                Map.of(
                        "topic", EventTopics.PAYMENT_EVENTS_V1,
                        "eventType", RefundEventContracts.REFUND_COMPLETED_EVENT_TYPE,
                        "refundId", refundId),
                Integer.class);
        return count == null ? 0 : count;
    }

    private static final class ControllableGateway implements PaymentGateway {
        private final Map<String, Function<RefundRequest, RefundResult>> refundHandlers = new ConcurrentHashMap<>();
        private final Map<String, Function<RefundQuery, RefundResult>> queryHandlers = new ConcurrentHashMap<>();
        private final AtomicInteger refundCalls = new AtomicInteger();
        private final AtomicInteger queryCalls = new AtomicInteger();

        void onRefund(String refundId, Function<RefundRequest, RefundResult> handler) {
            refundHandlers.put(refundId, handler);
        }

        void onQuery(String refundId, Function<RefundQuery, RefundResult> handler) {
            queryHandlers.put(refundId, handler);
        }

        int refundCallCount() {
            return refundCalls.get();
        }

        int queryCallCount() {
            return queryCalls.get();
        }

        void reset() {
            refundHandlers.clear();
            queryHandlers.clear();
            refundCalls.set(0);
            queryCalls.set(0);
        }

        @Override
        public String provider() {
            return "mock";
        }

        @Override
        public PaymentResult charge(ChargeRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PaymentResult queryPayment(PaymentQuery query) {
            throw new UnsupportedOperationException();
        }

        @Override
        public RefundResult refund(RefundRequest request) {
            refundCalls.incrementAndGet();
            Function<RefundRequest, RefundResult> handler = refundHandlers.get(request.refundId());
            if (handler == null) {
                return new RefundResult.Succeeded("mrf_default_" + request.refundId(),
                        request.amountMinor(), request.currency(), T0);
            }
            return handler.apply(request);
        }

        @Override
        public RefundResult queryRefund(RefundQuery query) {
            queryCalls.incrementAndGet();
            Function<RefundQuery, RefundResult> handler = queryHandlers.get(query.refundId());
            if (handler == null) {
                return new RefundResult.NotFound();
            }
            return handler.apply(query);
        }

        @Override
        public SettlementPage fetchSettlementRecords(Instant from, Instant to, String cursor) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void set(Instant instant) {
            current.set(instant);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
