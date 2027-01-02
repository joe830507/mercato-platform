package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.github.joe830507.mercato.libs.outbox.OutboxRelay;
import io.github.joe830507.mercato.libs.outbox.OutboxWriter;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.MeterRegistry;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

/**
 * Full-application PAY4 contract test verifying {@code mercato.payment.request_refund} consumption,
 * Mock PSP refund execution, {@code mercato.payment.refund_completed} JSON Schema compliance,
 * and {@link EventTopics#PAYMENT_COMMANDS_V1} pre-registered outbox failure metrics.
 */
@SpringBootTest(
        classes = {MercatoApplication.class, TestTokens.Decoders.class},
        properties = {
                "mercato.payment.provider=mock",
                "mercato.outbox.relay-scheduling-enabled=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.logging.export.otlp.enabled=false",
                "mercato.security.buyer.issuer-uri=" + TestTokens.BUYER_ISSUER,
                "mercato.security.staff.issuer-uri=" + TestTokens.STAFF_ISSUER
        })
@ActiveProfiles("test")
@Testcontainers
class PaymentRefundContractIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry::add, POSTGRES, REDIS);
    }

    @Autowired
    private ApplicationContext context;

    @Autowired
    private NamedParameterJdbcTemplate jdbc;

    @Autowired
    private TransactionTemplate txTemplate;

    @Autowired
    private OutboxWriter outboxWriter;

    @Autowired
    private OutboxRelay outboxRelay;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private Clock clock;

    @BeforeEach
    void cleanOutbox() {
        txTemplate.executeWithoutResult(tx -> jdbc.getJdbcOperations().execute(
                "TRUNCATE mercato_outbox.outbox_events, mercato_outbox.outbox_partitions, mercato_outbox.processed_events RESTART IDENTITY"));
    }

    @Test
    void refundCommandToCompletedEventMatchesJsonSchemasAndPreRegistersCommandsTopicMetric() throws Exception {
        // 1. OutboxRelay pre-registers mercato_outbox_failed_total{topic="mercato.payment.commands.v1"} at 0
        assertThat(meterRegistry.get(OutboxRelay.FAILED_METRIC_NAME)
                .tag("topic", EventTopics.PAYMENT_COMMANDS_V1)
                .counter()
                .count()).isEqualTo(0.0);

        // 2. Seed a SUCCEEDED payment directly in both mercato_payment.payments and mercato_mock_psp.transactions
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        String paymentId = "pay_pay4_schema_01";
        String checkoutId = "chk_pay4_schema_01";
        String orderId = "ord_pay4_schema_01";
        String providerTxId = "mpt_pay4_schema_01";

        txTemplate.executeWithoutResult(tx -> {
            jdbc.update("""
                    INSERT INTO mercato_payment.payments (
                        payment_id, checkout_id, buyer_id, idempotency_key, content_hash, provider,
                        amount_minor, currency, payment_deadline_at, status,
                        query_count, next_query_at, created_at, updated_at
                    ) VALUES (
                        :paymentId, :checkoutId, 'buyer_schema', 'key_schema_01', :hash, 'mock',
                        128000, 'TWD', :deadline, 'PENDING',
                        0, :nextQuery, :now, :now
                    )
                    """, new MapSqlParameterSource()
                    .addValue("paymentId", paymentId)
                    .addValue("checkoutId", checkoutId)
                    .addValue("hash", "b".repeat(64))
                    .addValue("deadline", OffsetDateTime.ofInstant(now.plusSeconds(900), ZoneOffset.UTC))
                    .addValue("nextQuery", OffsetDateTime.ofInstant(now.plusSeconds(60), ZoneOffset.UTC))
                    .addValue("now", nowUtc));

            jdbc.update("""
                    UPDATE mercato_payment.payments
                    SET status = 'SUCCEEDED',
                        provider_transaction_id = :txId,
                        provider_processed_at = :now,
                        first_confirmed_at = :now,
                        next_query_at = NULL,
                        updated_at = :now
                    WHERE payment_id = :paymentId
                    """, new MapSqlParameterSource()
                    .addValue("txId", providerTxId)
                    .addValue("now", nowUtc)
                    .addValue("paymentId", paymentId));

            jdbc.update("""
                    INSERT INTO mercato_mock_psp.transactions (
                        transaction_id, kind, merchant_reference, parent_transaction_id,
                        amount_minor, currency, status, failure_code,
                        card_brand, card_last4, behavior,
                        processed_at, created_at, updated_at
                    ) VALUES (
                        :txId, 'PAYMENT', :paymentId, NULL,
                        128000, 'TWD', 'SUCCEEDED', NULL,
                        'VISA', '0000', 'SUCCESS',
                        :now, :now, :now
                    )
                    """, new MapSqlParameterSource()
                    .addValue("txId", providerTxId)
                    .addValue("paymentId", paymentId)
                    .addValue("now", nowUtc));
        });

        // 3. Emit a schema-validated mercato.payment.request_refund command
        Map<String, Object> cmdData = Map.of(
                "checkoutId", checkoutId,
                "orderId", orderId,
                "paymentId", paymentId,
                "amountMinor", 128000L,
                "currency", "TWD",
                "reasonCode", "ORDER_CANCELLED");
        EventEnvelope<Map<String, Object>> cmdEnvelope = EventEnvelope.<Map<String, Object>>builder()
                .eventId(new UuidV7Generator(clock).generate())
                .eventType("mercato.payment.request_refund")
                .schemaVersion(1)
                .source("mercato/ordering")
                .occurredAt(now)
                .aggregateType("payment")
                .aggregateId(paymentId)
                .aggregateVersion(1L)
                .partitionKey(checkoutId)
                .checkoutId(checkoutId)
                .idempotencyKey(paymentId + ":refund")
                .correlationId("req_pay4_schema_01")
                .data(cmdData)
                .build();

        String cmdJson = objectMapper.writeValueAsString(cmdEnvelope);
        ContractSchemas.PAYMENT_REQUEST_REFUND.assertValid(cmdJson);

        txTemplate.executeWithoutResult(tx -> outboxWriter.write(EventTopics.PAYMENT_COMMANDS_V1, cmdEnvelope));
        assertThat(outboxRelay.pollOnce()).isEqualTo(1);

        // 4. Trigger RefundExecutor.executeDueRefunds() against the real Mock PSP
        Class<?> executorType = Class.forName("io.github.joe830507.mercato.payment.internal.RefundExecutor");
        Object executorBean = context.getBean(executorType);
        Method executeDueRefunds = executorType.getDeclaredMethod("executeDueRefunds");
        executeDueRefunds.setAccessible(true);
        int processed = (int) executeDueRefunds.invoke(executorBean);
        assertThat(processed).isEqualTo(1);

        // 5. Verify refund row is SUCCEEDED and emitted refund_completed event passes JSON Schema
        String refundId = jdbc.queryForObject(
                "SELECT refund_id FROM mercato_payment.refunds WHERE payment_id = :paymentId AND status = 'SUCCEEDED'",
                Map.of("paymentId", paymentId),
                String.class);
        assertThat(refundId).startsWith("rfd_");

        String completedPayload = jdbc.queryForObject(
                """
                SELECT payload::text FROM mercato_outbox.outbox_events
                WHERE topic = :topic
                  AND event_type = 'mercato.payment.refund_completed'
                  AND aggregate_id = :refundId
                """,
                Map.of("topic", EventTopics.PAYMENT_EVENTS_V1, "refundId", refundId),
                String.class);
        ContractSchemas.PAYMENT_REFUND_COMPLETED.assertValid(completedPayload);
        assertThat(completedPayload).doesNotContain("providerTransactionId");
        assertThat(completedPayload).doesNotContain("providerRefundId");
    }

    @Test
    void realMockPspRetryAfterFailedProcessingAndCrashFindsNewSuccessWithoutDuplicateRefund() throws Exception {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        String paymentId = "pay_pay4_e2e_retry_crash";
        String checkoutId = "chk_pay4_e2e_retry_crash";
        String orderId = "ord_pay4_e2e_retry_crash";
        String providerTxId = "mpt_pay4_e2e_retry_crash";

        // 1. Seed SUCCEEDED payment with REFUND_PROCESSING behavior in Mock PSP
        txTemplate.executeWithoutResult(tx -> {
            jdbc.update("""
                    INSERT INTO mercato_payment.payments (
                        payment_id, checkout_id, buyer_id, idempotency_key, content_hash, provider,
                        amount_minor, currency, payment_deadline_at, status,
                        query_count, next_query_at, created_at, updated_at
                    ) VALUES (
                        :paymentId, :checkoutId, 'buyer_retry_crash', 'key_retry_crash', :hash, 'mock',
                        128000, 'TWD', :deadline, 'PENDING',
                        0, :nextQuery, :now, :now
                    )
                    """, new MapSqlParameterSource()
                    .addValue("paymentId", paymentId)
                    .addValue("checkoutId", checkoutId)
                    .addValue("hash", "c".repeat(64))
                    .addValue("deadline", OffsetDateTime.ofInstant(now.plusSeconds(900), ZoneOffset.UTC))
                    .addValue("nextQuery", OffsetDateTime.ofInstant(now.plusSeconds(60), ZoneOffset.UTC))
                    .addValue("now", nowUtc));

            jdbc.update("""
                    UPDATE mercato_payment.payments
                    SET status = 'SUCCEEDED',
                        provider_transaction_id = :txId,
                        provider_processed_at = :now,
                        first_confirmed_at = :now,
                        next_query_at = NULL,
                        updated_at = :now
                    WHERE payment_id = :paymentId
                    """, new MapSqlParameterSource()
                    .addValue("txId", providerTxId)
                    .addValue("now", nowUtc)
                    .addValue("paymentId", paymentId));

            jdbc.update("""
                    INSERT INTO mercato_mock_psp.transactions (
                        transaction_id, kind, merchant_reference, parent_transaction_id,
                        amount_minor, currency, status, failure_code,
                        card_brand, card_last4, behavior,
                        processed_at, created_at, updated_at
                    ) VALUES (
                        :txId, 'PAYMENT', :paymentId, NULL,
                        128000, 'TWD', 'SUCCEEDED', NULL,
                        'VISA', '0000', 'REFUND_PROCESSING',
                        :now, :now, :now
                    )
                    """, new MapSqlParameterSource()
                    .addValue("txId", providerTxId)
                    .addValue("paymentId", paymentId)
                    .addValue("now", nowUtc));
        });

        // 2. Consume refund command -> PENDING refund
        EventEnvelope<Map<String, Object>> cmdEnvelope = EventEnvelope.<Map<String, Object>>builder()
                .eventId(new UuidV7Generator(clock).generate())
                .eventType("mercato.payment.request_refund")
                .schemaVersion(1)
                .source("mercato/ordering")
                .occurredAt(now)
                .aggregateType("payment")
                .aggregateId(paymentId)
                .aggregateVersion(1L)
                .partitionKey(checkoutId)
                .checkoutId(checkoutId)
                .idempotencyKey(paymentId + ":refund")
                .correlationId("req_pay4_e2e_retry_crash")
                .data(Map.of(
                        "checkoutId", checkoutId,
                        "orderId", orderId,
                        "paymentId", paymentId,
                        "amountMinor", 128000L,
                        "currency", "TWD",
                        "reasonCode", "ORDER_CANCELLED"))
                .build();
        txTemplate.executeWithoutResult(tx -> outboxWriter.write(EventTopics.PAYMENT_COMMANDS_V1, cmdEnvelope));
        assertThat(outboxRelay.pollOnce()).isEqualTo(1);

        String refundId = jdbc.queryForObject(
                "SELECT refund_id FROM mercato_payment.refunds WHERE payment_id = :paymentId",
                Map.of("paymentId", paymentId),
                String.class);

        // 3. First attempt: Mock PSP returns Processing with providerRefundId = X; stored on refunds row
        Class<?> executorType = Class.forName("io.github.joe830507.mercato.payment.internal.RefundExecutor");
        Object executorBean = context.getBean(executorType);
        Method executeDueRefunds = executorType.getDeclaredMethod("executeDueRefunds");
        executeDueRefunds.setAccessible(true);
        assertThat((int) executeDueRefunds.invoke(executorBean)).isEqualTo(1);

        String firstProviderRefundId = jdbc.queryForObject(
                "SELECT provider_refund_id FROM mercato_payment.refunds WHERE refund_id = :refundId",
                Map.of("refundId", refundId),
                String.class);
        assertThat(firstProviderRefundId).startsWith("mrf_");

        // 4. First attempt X explicitly fails at Mock PSP; parent payment switches to SUCCESS for retry
        txTemplate.executeWithoutResult(tx -> {
            jdbc.update("""
                    UPDATE mercato_mock_psp.transactions
                    SET status = 'FAILED',
                        failure_code = 'PROVIDER_REJECTED',
                        resolve_at = NULL,
                        resolved_status = NULL,
                        processed_at = :now,
                        updated_at = :now
                    WHERE transaction_id = :txId
                    """, new MapSqlParameterSource()
                    .addValue("now", nowUtc)
                    .addValue("txId", firstProviderRefundId));

            jdbc.update("""
                    UPDATE mercato_mock_psp.transactions
                    SET behavior = 'SUCCESS', updated_at = :now
                    WHERE transaction_id = :parentTxId
                    """, new MapSqlParameterSource()
                    .addValue("now", nowUtc)
                    .addValue("parentTxId", providerTxId));

            // Make refund due immediately
            jdbc.update("""
                    UPDATE mercato_payment.refunds
                    SET next_attempt_at = :dueAt
                    WHERE refund_id = :refundId
                    """, new MapSqlParameterSource()
                    .addValue("dueAt", OffsetDateTime.ofInstant(now.minusSeconds(1), ZoneOffset.UTC))
                    .addValue("refundId", refundId));
        });

        // 5. Simulate retry that succeeds at Mock PSP with new ID Y, then CRASHES before recording outcome:
        //    claimNext() acquires lease while refunds.provider_refund_id is still X, then call gateway.refund() directly
        //    without calling recordOutcome().
        Method claimNext = executorType.getDeclaredMethod("claimNext");
        claimNext.setAccessible(true);
        assertThat((java.util.Optional<?>) claimNext.invoke(executorBean)).isPresent();

        Class<?> gatewayType = Class.forName("io.github.joe830507.mercato.payment.internal.gateway.PaymentGateway");
        Class<?> refundReqType = Class.forName("io.github.joe830507.mercato.payment.internal.gateway.RefundRequest");
        Object gatewayBean = context.getBean(gatewayType);
        Object refundReq = refundReqType
                .getConstructor(String.class, String.class, String.class, long.class, String.class)
                .newInstance(refundId, paymentId, providerTxId, 128000L, "TWD");
        Object secondResult = gatewayType.getMethod("refund", refundReqType).invoke(gatewayBean, refundReq);
        assertThat(secondResult.getClass().getSimpleName()).isEqualTo("Succeeded");
        String secondProviderRefundId = (String) secondResult.getClass().getMethod("providerRefundId").invoke(secondResult);
        assertThat(secondProviderRefundId).isNotEqualTo(firstProviderRefundId);

        // Confirm DB still has stale provider_refund_id = X (crash before recordOutcome)
        assertThat(jdbc.queryForObject(
                "SELECT provider_refund_id FROM mercato_payment.refunds WHERE refund_id = :refundId",
                Map.of("refundId", refundId),
                String.class)).isEqualTo(firstProviderRefundId);

        // 6. Expire lease so takeover worker runs queryRefund(refundId, parentTxId, X) -> MUST find Y (SUCCEEDED)
        txTemplate.executeWithoutResult(tx -> jdbc.update("""
                UPDATE mercato_payment.refunds
                SET next_attempt_at = :expiredAt
                WHERE refund_id = :refundId
                """, new MapSqlParameterSource()
                .addValue("expiredAt", OffsetDateTime.ofInstant(now.minusSeconds(1), ZoneOffset.UTC))
                .addValue("refundId", refundId)));

        assertThat((int) executeDueRefunds.invoke(executorBean)).isEqualTo(1);

        // 7. Verify: refunds row is SUCCEEDED with Y, only 1 SUCCEEDED refund in Mock PSP,
        //    total REFUND calls = 2 (no 3rd duplicate send), and exactly 1 refund_completed event!
        Map<String, Object> refundRow = jdbc.queryForMap(
                "SELECT status, provider_refund_id FROM mercato_payment.refunds WHERE refund_id = :refundId",
                Map.of("refundId", refundId));
        assertThat(refundRow.get("status")).isEqualTo("SUCCEEDED");
        assertThat(refundRow.get("provider_refund_id")).isEqualTo(secondProviderRefundId);

        Integer succeededCountInPsp = jdbc.queryForObject(
                """
                SELECT count(*) FROM mercato_mock_psp.transactions
                WHERE kind = 'REFUND' AND merchant_reference = :refundId AND status = 'SUCCEEDED'
                """,
                Map.of("refundId", refundId),
                Integer.class);
        assertThat(succeededCountInPsp).isEqualTo(1);

        Integer totalRefundCalls = jdbc.queryForObject(
                """
                SELECT count(*) FROM mercato_mock_psp.calls
                WHERE operation = 'REFUND' AND merchant_reference = :refundId
                """,
                Map.of("refundId", refundId),
                Integer.class);
        assertThat(totalRefundCalls).isEqualTo(2);

        Integer completedEvents = jdbc.queryForObject(
                """
                SELECT count(*) FROM mercato_outbox.outbox_events
                WHERE topic = :topic
                  AND event_type = 'mercato.payment.refund_completed'
                  AND aggregate_id = :refundId
                """,
                Map.of("topic", EventTopics.PAYMENT_EVENTS_V1, "refundId", refundId),
                Integer.class);
        assertThat(completedEvents).isEqualTo(1);
    }
}
