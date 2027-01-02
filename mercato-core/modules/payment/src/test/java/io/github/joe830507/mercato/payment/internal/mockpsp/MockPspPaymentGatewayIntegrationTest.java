package io.github.joe830507.mercato.payment.internal.mockpsp;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.github.joe830507.mercato.payment.internal.gateway.CardSummary;
import io.github.joe830507.mercato.payment.internal.gateway.ChargeRequest;
import io.github.joe830507.mercato.payment.internal.gateway.IndeterminateReason;
import io.github.joe830507.mercato.payment.internal.gateway.PaymentFailureCode;
import io.github.joe830507.mercato.payment.internal.gateway.PaymentQuery;
import io.github.joe830507.mercato.payment.internal.gateway.PaymentResult;
import io.github.joe830507.mercato.payment.internal.gateway.RefundFailureCode;
import io.github.joe830507.mercato.payment.internal.gateway.RefundQuery;
import io.github.joe830507.mercato.payment.internal.gateway.RefundRequest;
import io.github.joe830507.mercato.payment.internal.gateway.RefundResult;
import io.github.joe830507.mercato.payment.internal.gateway.SettlementPage;
import io.github.joe830507.mercato.payment.internal.gateway.SettlementRecord;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Integration tests for {@link MockPspPaymentGateway}, {@link MockPspControl}, its isolated Flyway migration,
 * {@code REQUIRES_NEW} rollback isolation, concurrency serialization, all 19 {@code tok_mock_*} behaviors,
 * settlement pagination and due-processing resolution, refund strictness, and PCI-DSS zero-token-persistence.
 */
@Testcontainers
class MockPspPaymentGatewayIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    private static DataSource dataSource;
    private static JdbcClient jdbcClient;
    private static PlatformTransactionManager txManager;
    private static MutableClock clock;
    private static MockPspControl control;
    private static MockPspPaymentGateway gateway;

    @BeforeAll
    static void setUpAll() {
        dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbcClient = JdbcClient.create(dataSource);
        txManager = new DataSourceTransactionManager(dataSource);
        clock = new MutableClock(Instant.parse("2027-01-02T02:00:00.123456789Z"));

        MockPspConfiguration config = new MockPspConfiguration();
        control = config.mockPspControl(dataSource, jdbcClient, txManager, clock);
        gateway = (MockPspPaymentGateway) config.mockPspPaymentGateway(jdbcClient, txManager, clock, control);
    }

    @BeforeEach
    void reset() {
        control.resetOverrides();
        clock.set(Instant.parse("2027-01-02T02:00:00.123456789Z"));
        jdbcClient.sql("TRUNCATE mercato_mock_psp.transactions, mercato_mock_psp.calls, mercato_mock_psp.webhook_deliveries RESTART IDENTITY")
                .update();
    }

    @Test
    void chargeAndQueryCoverImmediateTimeoutProcessingAndUnrecognizedTokens() {
        // tok_mock_success -> microsecond-truncated processedAt + VISA 0000 + 1 webhook queued
        PaymentResult r1 = gateway.charge(new ChargeRequest("pay_s1", "chk_1", 128000L, "TWD", "tok_mock_success"));
        assertThat(r1).isInstanceOf(PaymentResult.Succeeded.class);
        var s1 = (PaymentResult.Succeeded) r1;
        assertThat(s1.amountMinor()).isEqualTo(128000L);
        assertThat(s1.currency()).isEqualTo("TWD");
        assertThat(s1.processedAt()).isEqualTo(Instant.parse("2027-01-02T02:00:00.123456Z"));
        assertThat(s1.card()).isEqualTo(new CardSummary("VISA", "0000"));
        assertThat(control.pendingWebhookDeliveryCount()).isEqualTo(1L);

        // Idempotent repeat charge for same paymentId returns same txId without creating a second row
        PaymentResult r1Repeat = gateway.charge(new ChargeRequest("pay_s1", "chk_1", 128000L, "TWD", "tok_mock_success"));
        assertThat(r1Repeat).isEqualTo(s1);

        // Declined & insufficient funds
        assertThat(gateway.charge(new ChargeRequest("pay_dec", "chk_2", 10000L, "TWD", "tok_mock_declined")))
                .isInstanceOfSatisfying(PaymentResult.Failed.class,
                        f -> assertThat(f.code()).isEqualTo(PaymentFailureCode.CARD_DECLINED));
        assertThat(gateway.charge(new ChargeRequest("pay_ins", "chk_3", 10000L, "TWD", "tok_mock_insufficient_funds")))
                .isInstanceOfSatisfying(PaymentResult.Failed.class,
                        f -> assertThat(f.code()).isEqualTo(PaymentFailureCode.INSUFFICIENT_FUNDS));

        // Unrecognized token -> INVALID_PAYMENT_METHOD and zero token persistence (PCI-DSS probe)
        assertThat(gateway.charge(new ChargeRequest("pay_probe", "chk_4", 10000L, "TWD", "tok_probe_pci_9876")))
                .isEqualTo(new PaymentResult.Failed(PaymentFailureCode.INVALID_PAYMENT_METHOD, null));
        assertThat(countTokenOccurrences("tok_probe_pci_9876")).isZero();

        // tok_mock_timeout_charged: charge -> TIMEOUT, query -> Succeeded
        assertThat(gateway.charge(new ChargeRequest("pay_tc", "chk_5", 10000L, "TWD", "tok_mock_timeout_charged")))
                .isEqualTo(new PaymentResult.Indeterminate(IndeterminateReason.TIMEOUT));
        assertThat(gateway.queryPayment(new PaymentQuery("pay_tc", null, clock.instant())))
                .isInstanceOf(PaymentResult.Succeeded.class);

        // tok_mock_timeout_not_charged: charge -> TIMEOUT, query -> NotFound
        assertThat(gateway.charge(new ChargeRequest("pay_tnc", "chk_6", 10000L, "TWD", "tok_mock_timeout_not_charged")))
                .isEqualTo(new PaymentResult.Indeterminate(IndeterminateReason.TIMEOUT));
        assertThat(gateway.queryPayment(new PaymentQuery("pay_tnc", null, clock.instant())))
                .isEqualTo(new PaymentResult.NotFound());

        // tok_mock_processing_success & tok_mock_processing_declined resolve after 60s
        assertThat(gateway.charge(new ChargeRequest("pay_ps", "chk_7", 10000L, "TWD", "tok_mock_processing_success")))
                .isInstanceOf(PaymentResult.Processing.class);
        assertThat(gateway.charge(new ChargeRequest("pay_pd", "chk_8", 10000L, "TWD", "tok_mock_processing_declined")))
                .isInstanceOf(PaymentResult.Processing.class);

        clock.advance(Duration.ofSeconds(59));
        assertThat(gateway.queryPayment(new PaymentQuery("pay_ps", null, clock.instant())))
                .isInstanceOf(PaymentResult.Processing.class);

        clock.advance(Duration.ofSeconds(1));
        assertThat(gateway.queryPayment(new PaymentQuery("pay_ps", null, clock.instant())))
                .isInstanceOf(PaymentResult.Succeeded.class);
        assertThat(gateway.queryPayment(new PaymentQuery("pay_pd", null, clock.instant())))
                .isInstanceOfSatisfying(PaymentResult.Failed.class,
                        f -> assertThat(f.code()).isEqualTo(PaymentFailureCode.CARD_DECLINED));
    }

    @Test
    void allFourWebhookTokensQueueExpectedPendingDeliveries() {
        Instant start = Instant.parse("2027-01-02T02:00:00.123456Z");

        // 1. tok_mock_webhook_duplicate: 3 pending rows with identical event_id
        PaymentResult dup = gateway.charge(new ChargeRequest("pay_wh_dup", "chk_1", 10000L, "TWD", "tok_mock_webhook_duplicate"));
        assertThat(dup).isInstanceOf(PaymentResult.Succeeded.class);
        List<WebhookRow> dupRows = loadWebhookDeliveriesFor("pay_wh_dup");
        assertThat(dupRows).hasSize(3);
        assertThat(dupRows.stream().map(WebhookRow::eventId).distinct()).hasSize(1);
        assertThat(dupRows).allMatch(r -> "payment.succeeded".equals(r.eventType()));

        // 2. tok_mock_webhook_out_of_order: payment.succeeded first, then payment.failed
        PaymentResult ooo = gateway.charge(new ChargeRequest("pay_wh_ooo", "chk_2", 10000L, "TWD", "tok_mock_webhook_out_of_order"));
        assertThat(ooo).isInstanceOf(PaymentResult.Succeeded.class);
        List<WebhookRow> oooRows = loadWebhookDeliveriesFor("pay_wh_ooo");
        assertThat(oooRows).hasSize(2);
        assertThat(oooRows.get(0).eventType()).isEqualTo("payment.succeeded");
        assertThat(oooRows.get(1).eventType()).isEqualTo("payment.failed");
        assertThat(oooRows.get(1).nextAttemptAt()).isAfter(oooRows.get(0).nextAttemptAt());

        // 3. tok_mock_webhook_amount_mismatch: webhook payload has amountMinor - 100, queryPayment has exact amount
        PaymentResult mismatch = gateway.charge(new ChargeRequest("pay_wh_mis", "chk_3", 10000L, "TWD", "tok_mock_webhook_amount_mismatch"));
        assertThat(mismatch).isEqualTo(new PaymentResult.Indeterminate(IndeterminateReason.TIMEOUT));
        PaymentResult queried = gateway.queryPayment(new PaymentQuery("pay_wh_mis", null, clock.instant()));
        assertThat(queried).isInstanceOfSatisfying(PaymentResult.Succeeded.class,
                s -> assertThat(s.amountMinor()).isEqualTo(10000L));
        List<WebhookRow> misRows = loadWebhookDeliveriesFor("pay_wh_mis");
        assertThat(misRows).hasSize(1);
        assertThat(misRows.getFirst().payloadJson()).contains("\"amountMinor\":9900");

        // 4. tok_mock_webhook_delayed: webhook is due exactly 5 minutes after charge
        PaymentResult delayed = gateway.charge(new ChargeRequest("pay_wh_del", "chk_4", 10000L, "TWD", "tok_mock_webhook_delayed"));
        assertThat(delayed).isEqualTo(new PaymentResult.Indeterminate(IndeterminateReason.TIMEOUT));
        List<WebhookRow> delRows = loadWebhookDeliveriesFor("pay_wh_del");
        assertThat(delRows).hasSize(1);
        assertThat(delRows.getFirst().eventType()).isEqualTo("payment.succeeded");
        assertThat(delRows.getFirst().nextAttemptAt()).isEqualTo(start.plus(Duration.ofMinutes(5)));
    }

    @Test
    void refundBehaviorsIdempotencyAndStrictValidationWork() {
        // tok_mock_refund_fail_twice: fails 2x, succeeds 3rd time
        var p1 = (PaymentResult.Succeeded) gateway.charge(
                new ChargeRequest("pay_rf2", "chk_1", 20000L, "TWD", "tok_mock_refund_fail_twice"));
        RefundRequest r1 = new RefundRequest("rfd_rf2", "pay_rf2", p1.transactionId(), 20000L, "TWD");
        assertThat(gateway.refund(r1)).isEqualTo(new RefundResult.Failed(RefundFailureCode.PROVIDER_REJECTED));
        assertThat(gateway.refund(r1)).isEqualTo(new RefundResult.Failed(RefundFailureCode.PROVIDER_REJECTED));
        RefundResult r1Third = gateway.refund(r1);
        assertThat(r1Third).isInstanceOf(RefundResult.Succeeded.class);

        // Resending the SAME refundId returns the original succeeded result
        assertThat(gateway.refund(r1)).isEqualTo(r1Third);

        // A DIFFERENT refundId on an already-refunded payment is rejected with INVALID_REQUEST
        assertThat(gateway.refund(new RefundRequest("rfd_rf2_other", "pay_rf2", p1.transactionId(), 20000L, "TWD")))
                .isEqualTo(new RefundResult.Failed(RefundFailureCode.INVALID_REQUEST));

        // Mismatched amount or currency is rejected with INVALID_REQUEST
        var pStrict = (PaymentResult.Succeeded) gateway.charge(
                new ChargeRequest("pay_strict", "chk_strict", 20000L, "TWD", "tok_mock_success"));
        assertThat(gateway.refund(new RefundRequest("rfd_bad_amt", "pay_strict", pStrict.transactionId(), 10000L, "TWD")))
                .isEqualTo(new RefundResult.Failed(RefundFailureCode.INVALID_REQUEST));
        assertThat(gateway.refund(new RefundRequest("rfd_bad_cur", "pay_strict", pStrict.transactionId(), 20000L, "USD")))
                .isEqualTo(new RefundResult.Failed(RefundFailureCode.INVALID_REQUEST));
        assertThat(gateway.refund(new RefundRequest("rfd_bad_pay", "pay_other", pStrict.transactionId(), 20000L, "TWD")))
                .isEqualTo(new RefundResult.Failed(RefundFailureCode.INVALID_REQUEST));

        // tok_mock_refund_fail_always
        var p2 = (PaymentResult.Succeeded) gateway.charge(
                new ChargeRequest("pay_rfa", "chk_2", 20000L, "TWD", "tok_mock_refund_fail_always"));
        RefundRequest r2 = new RefundRequest("rfd_rfa", "pay_rfa", p2.transactionId(), 20000L, "TWD");
        for (int i = 0; i < 6; i++) {
            assertThat(gateway.refund(r2)).isEqualTo(new RefundResult.Failed(RefundFailureCode.PROVIDER_REJECTED));
        }

        // tok_mock_refund_timeout_refunded: refund -> TIMEOUT, queryRefund -> Succeeded
        var p3 = (PaymentResult.Succeeded) gateway.charge(
                new ChargeRequest("pay_rtr", "chk_3", 20000L, "TWD", "tok_mock_refund_timeout_refunded"));
        RefundRequest r3 = new RefundRequest("rfd_rtr", "pay_rtr", p3.transactionId(), 20000L, "TWD");
        assertThat(gateway.refund(r3)).isEqualTo(new RefundResult.Indeterminate(IndeterminateReason.TIMEOUT));
        assertThat(gateway.queryRefund(new RefundQuery("rfd_rtr", p3.transactionId(), null)))
                .isInstanceOf(RefundResult.Succeeded.class);

        // tok_mock_refund_processing: Processing for 10m, then Succeeded on queryRefund
        var p4 = (PaymentResult.Succeeded) gateway.charge(
                new ChargeRequest("pay_rp", "chk_4", 20000L, "TWD", "tok_mock_refund_processing"));
        RefundRequest r4 = new RefundRequest("rfd_rp", "pay_rp", p4.transactionId(), 20000L, "TWD");
        assertThat(gateway.refund(r4)).isInstanceOf(RefundResult.Processing.class);
        clock.advance(Duration.ofMinutes(9));
        assertThat(gateway.queryRefund(new RefundQuery("rfd_rp", p4.transactionId(), null)))
                .isInstanceOf(RefundResult.Processing.class);
        clock.advance(Duration.ofMinutes(1));
        assertThat(gateway.queryRefund(new RefundQuery("rfd_rp", p4.transactionId(), null)))
                .isInstanceOf(RefundResult.Succeeded.class);
    }

    @Test
    void concurrentChargeAndRefundSerializeAndRecordAllCalls() throws Exception {
        int threads = 20;
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            // 20 concurrent charges for the same paymentId
            CountDownLatch chargeStart = new CountDownLatch(1);
            List<Future<PaymentResult>> chargeFutures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                chargeFutures.add(pool.submit(() -> {
                    chargeStart.await(10, TimeUnit.SECONDS);
                    return gateway.charge(new ChargeRequest("pay_conc_1", "chk_c1", 10000L, "TWD", "tok_mock_success"));
                }));
            }
            chargeStart.countDown();

            List<PaymentResult> chargeResults = new ArrayList<>();
            for (Future<PaymentResult> future : chargeFutures) {
                chargeResults.add(future.get(30, TimeUnit.SECONDS));
            }
            assertThat(chargeResults).allMatch(PaymentResult.Succeeded.class::isInstance);
            Set<String> txIds = chargeResults.stream()
                    .map(r -> ((PaymentResult.Succeeded) r).transactionId())
                    .collect(Collectors.toSet());
            assertThat(txIds).hasSize(1);
            assertThat(countTransactions("PAYMENT", "pay_conc_1")).isEqualTo(1L);
            assertThat(control.chargeCallCount("pay_conc_1")).isEqualTo(threads);

            String paymentTxId = txIds.iterator().next();

            // 20 concurrent refunds for the same refundId on that payment
            CountDownLatch refundStart = new CountDownLatch(1);
            List<Future<RefundResult>> refundFutures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                refundFutures.add(pool.submit(() -> {
                    refundStart.await(10, TimeUnit.SECONDS);
                    return gateway.refund(new RefundRequest("rfd_conc_1", "pay_conc_1", paymentTxId, 10000L, "TWD"));
                }));
            }
            refundStart.countDown();

            List<RefundResult> refundResults = new ArrayList<>();
            for (Future<RefundResult> future : refundFutures) {
                refundResults.add(future.get(30, TimeUnit.SECONDS));
            }
            assertThat(refundResults).allMatch(RefundResult.Succeeded.class::isInstance);
            Set<String> refundIds = refundResults.stream()
                    .map(r -> ((RefundResult.Succeeded) r).providerRefundId())
                    .collect(Collectors.toSet());
            assertThat(refundIds).hasSize(1);
            assertThat(countTransactions("REFUND", "rfd_conc_1")).isEqualTo(1L);
            assertThat(control.refundCallCount("rfd_conc_1")).isEqualTo(threads);
        }
    }

    @Test
    void requiresNewCommitsEvenWhenOuterTransactionRollsBack() {
        TransactionTemplate outerTx = new TransactionTemplate(txManager);
        outerTx.executeWithoutResult(status -> {
            PaymentResult result = gateway.charge(
                    new ChargeRequest("pay_rollback", "chk_rb", 15000L, "TWD", "tok_mock_success"));
            assertThat(result).isInstanceOf(PaymentResult.Succeeded.class);
            status.setRollbackOnly();
        });

        // Despite outer rollback, Mock PSP committed its charge in REQUIRES_NEW
        assertThat(gateway.queryPayment(new PaymentQuery("pay_rollback", null, clock.instant())))
                .isInstanceOf(PaymentResult.Succeeded.class);
        assertThat(control.chargeCallCount("pay_rollback")).isEqualTo(1L);
    }

    @Test
    void settlementRecordsResolveDueProcessingTransactionsWithoutPriorQuery() {
        Instant t0 = Instant.parse("2027-01-02T02:00:00.123456Z");
        Instant from = t0.minusSeconds(1);

        // Processing payment (60s) and webhook_delayed (stays processing)
        gateway.charge(new ChargeRequest("pay_unqueried_ok", "chk_1", 10000L, "TWD", "tok_mock_processing_success"));
        gateway.charge(new ChargeRequest("pay_unqueried_fail", "chk_2", 10000L, "TWD", "tok_mock_processing_declined"));
        gateway.charge(new ChargeRequest("pay_delayed_still", "chk_3", 10000L, "TWD", "tok_mock_webhook_delayed"));

        // Processing refund (10m)
        var pRef = (PaymentResult.Succeeded) gateway.charge(
                new ChargeRequest("pay_unqueried_ref", "chk_4", 10000L, "TWD", "tok_mock_refund_processing"));
        assertThat(gateway.refund(new RefundRequest("rfd_unqueried", "pay_unqueried_ref", pRef.transactionId(), 10000L, "TWD")))
                .isInstanceOf(RefundResult.Processing.class);

        // Advance 10 minutes without calling queryPayment or queryRefund
        clock.advance(Duration.ofMinutes(10));
        Instant to = clock.instant().plusSeconds(1);

        SettlementPage page = gateway.fetchSettlementRecords(from, to, null);
        assertThat(page.records()).anyMatch(r -> "pay_unqueried_ok".equals(r.merchantReference())
                && r.kind() == SettlementRecord.Kind.PAYMENT
                && r.status() == SettlementRecord.Status.SUCCEEDED
                && r.processedAt().equals(t0.plusSeconds(60)));
        assertThat(page.records()).anyMatch(r -> "pay_unqueried_fail".equals(r.merchantReference())
                && r.kind() == SettlementRecord.Kind.PAYMENT
                && r.status() == SettlementRecord.Status.FAILED
                && r.processedAt().equals(t0.plusSeconds(60)));
        assertThat(page.records()).anyMatch(r -> "rfd_unqueried".equals(r.merchantReference())
                && r.kind() == SettlementRecord.Kind.REFUND
                && r.status() == SettlementRecord.Status.SUCCEEDED
                && r.processedAt().equals(t0.plus(Duration.ofMinutes(10))));
        // tok_mock_webhook_delayed must still remain unresolved until webhook/control
        assertThat(page.records()).noneMatch(r -> "pay_delayed_still".equals(r.merchantReference()));
    }

    @Test
    void settlementRecordsSupportPaginationAndAllFourReconBehaviors() {
        Instant from = clock.instant().minusSeconds(1);

        gateway.charge(new ChargeRequest("pay_rml", "chk_1", 10000L, "TWD", "tok_mock_recon_missing_local"));
        clock.advance(Duration.ofSeconds(1));
        gateway.charge(new ChargeRequest("pay_rmp", "chk_2", 10000L, "TWD", "tok_mock_recon_missing_psp"));
        clock.advance(Duration.ofSeconds(1));
        gateway.charge(new ChargeRequest("pay_ram", "chk_3", 10000L, "TWD", "tok_mock_recon_amount_mismatch"));
        clock.advance(Duration.ofSeconds(1));
        gateway.charge(new ChargeRequest("pay_rsm", "chk_4", 10000L, "TWD", "tok_mock_recon_status_mismatch"));

        Instant to = clock.instant().plusSeconds(1);
        control.setSettlementPageSize(2);

        List<SettlementRecord> all = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            SettlementPage page = gateway.fetchSettlementRecords(from, to, cursor);
            all.addAll(page.records());
            cursor = page.nextCursor();
            pages++;
        } while (cursor != null);

        assertThat(pages).isEqualTo(2);
        // pay_rmp is omitted; pay_rml emits 2 rows; pay_ram has +100; pay_rsm has FAILED
        assertThat(all).noneMatch(r -> "pay_rmp".equals(r.merchantReference()));
        assertThat(all).anyMatch(r -> "pay_missing_local_pay_rml".equals(r.merchantReference()));
        assertThat(all).anyMatch(r -> "pay_ram".equals(r.merchantReference()) && r.amountMinor() == 10100L);
        assertThat(all).anyMatch(r -> "pay_rsm".equals(r.merchantReference())
                && r.status() == SettlementRecord.Status.FAILED);
    }

    @Test
    void mockPspControlOverridesPaymentAndRefundOutcomes() {
        gateway.charge(new ChargeRequest("pay_ctrl", "chk_1", 10000L, "TWD", "tok_mock_webhook_delayed"));
        // Stays PROCESSING on queryPayment until control flips it
        clock.advance(Duration.ofMinutes(10));
        assertThat(gateway.queryPayment(new PaymentQuery("pay_ctrl", null, clock.instant())))
                .isInstanceOf(PaymentResult.Processing.class);

        control.forcePaymentSucceeded("pay_ctrl");
        var succeeded = (PaymentResult.Succeeded) gateway.queryPayment(
                new PaymentQuery("pay_ctrl", null, clock.instant()));
        assertThat(succeeded.amountMinor()).isEqualTo(10000L);

        control.setRefundFailureCount("pay_ctrl", 1);
        RefundRequest r = new RefundRequest("rfd_ctrl", "pay_ctrl", succeeded.transactionId(), 10000L, "TWD");
        assertThat(gateway.refund(r)).isEqualTo(new RefundResult.Failed(RefundFailureCode.PROVIDER_REJECTED));
        assertThat(gateway.refund(r)).isInstanceOf(RefundResult.Succeeded.class);
    }

    private long countTransactions(String kind, String merchantReference) {
        Long count = jdbcClient.sql("""
                SELECT count(*) FROM mercato_mock_psp.transactions
                WHERE kind = :kind AND merchant_reference = :ref
                """)
                .param("kind", kind)
                .param("ref", merchantReference)
                .query(Long.class)
                .single();
        return count == null ? 0L : count;
    }

    private List<WebhookRow> loadWebhookDeliveriesFor(String paymentId) {
        return jdbcClient.sql("""
                SELECT event_id, event_type, payload_json, next_attempt_at
                FROM mercato_mock_psp.webhook_deliveries
                WHERE payload_json LIKE :p
                ORDER BY next_attempt_at ASC, delivery_id ASC
                """)
                .param("p", "%\"paymentId\":\"" + paymentId + "\"%")
                .query((rs, rowNum) -> new WebhookRow(
                        rs.getString("event_id"),
                        rs.getString("event_type"),
                        rs.getString("payload_json"),
                        rs.getObject("next_attempt_at", OffsetDateTime.class).toInstant()))
                .list();
    }

    private long countTokenOccurrences(String probe) {
        Long txHits = jdbcClient.sql("""
                SELECT count(*) FROM mercato_mock_psp.transactions
                WHERE transaction_id LIKE :p OR merchant_reference LIKE :p OR behavior LIKE :p
                """).param("p", "%" + probe + "%").query(Long.class).single();
        Long callHits = jdbcClient.sql("""
                SELECT count(*) FROM mercato_mock_psp.calls
                WHERE merchant_reference LIKE :p OR outcome LIKE :p
                """).param("p", "%" + probe + "%").query(Long.class).single();
        Long whHits = jdbcClient.sql("""
                SELECT count(*) FROM mercato_mock_psp.webhook_deliveries
                WHERE payload_json LIKE :p
                """).param("p", "%" + probe + "%").query(Long.class).single();
        return (txHits == null ? 0 : txHits) + (callHits == null ? 0 : callHits) + (whHits == null ? 0 : whHits);
    }

    private record WebhookRow(String eventId, String eventType, String payloadJson, Instant nextAttemptAt) {
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void set(Instant instant) {
            current.set(instant);
        }

        void advance(Duration duration) {
            current.updateAndGet(i -> i.plus(duration));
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
