package io.github.joe830507.mercato.payment.internal.mockpsp;

import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.github.joe830507.mercato.payment.internal.gateway.CardSummary;
import io.github.joe830507.mercato.payment.internal.gateway.ChargeRequest;
import io.github.joe830507.mercato.payment.internal.gateway.IndeterminateReason;
import io.github.joe830507.mercato.payment.internal.gateway.PaymentFailureCode;
import io.github.joe830507.mercato.payment.internal.gateway.PaymentGateway;
import io.github.joe830507.mercato.payment.internal.gateway.PaymentQuery;
import io.github.joe830507.mercato.payment.internal.gateway.PaymentResult;
import io.github.joe830507.mercato.payment.internal.gateway.RefundFailureCode;
import io.github.joe830507.mercato.payment.internal.gateway.RefundQuery;
import io.github.joe830507.mercato.payment.internal.gateway.RefundRequest;
import io.github.joe830507.mercato.payment.internal.gateway.RefundResult;
import io.github.joe830507.mercato.payment.internal.gateway.SettlementPage;
import io.github.joe830507.mercato.payment.internal.gateway.SettlementRecord;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Local/test Mock PSP implementation of {@link PaymentGateway} (docs/design/payment.md §10.4).
 *
 * Every operation runs in its own {@code REQUIRES_NEW} transaction against {@code mercato_mock_psp}
 * so caller rollbacks never erase charges or refunds recorded by the provider.
 */
final class MockPspPaymentGateway implements PaymentGateway {

    static final String PROVIDER_NAME = "mock";
    private static final String DEFAULT_CARD_BRAND = "VISA";
    private static final String DEFAULT_CARD_LAST4 = "0000";
    private static final Duration PROCESSING_DELAY = Duration.ofSeconds(60);
    private static final Duration WEBHOOK_DELAY = Duration.ofMinutes(5);
    private static final Duration REFUND_PROCESSING_DELAY = Duration.ofMinutes(10);

    private final JdbcClient jdbcClient;
    private final TransactionTemplate requiresNew;
    private final Clock clock;
    private final UuidV7Generator idGenerator;
    private final MockPspControl control;

    MockPspPaymentGateway(
            JdbcClient jdbcClient,
            PlatformTransactionManager transactionManager,
            Clock clock,
            MockPspControl control) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.idGenerator = new UuidV7Generator(this.clock);
        this.control = Objects.requireNonNull(control, "control");
        this.requiresNew = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public String provider() {
        return PROVIDER_NAME;
    }

    @Override
    public PaymentResult charge(ChargeRequest request) {
        Objects.requireNonNull(request, "request");
        return requiresNew.execute(status -> doCharge(request));
    }

    @Override
    public PaymentResult queryPayment(PaymentQuery query) {
        Objects.requireNonNull(query, "query");
        return requiresNew.execute(status -> doQueryPayment(query));
    }

    @Override
    public RefundResult refund(RefundRequest request) {
        Objects.requireNonNull(request, "request");
        return requiresNew.execute(status -> doRefund(request));
    }

    @Override
    public RefundResult queryRefund(RefundQuery query) {
        Objects.requireNonNull(query, "query");
        return requiresNew.execute(status -> doQueryRefund(query));
    }

    @Override
    public SettlementPage fetchSettlementRecords(Instant from, Instant to, String cursor) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        return requiresNew.execute(status -> doFetchSettlementRecords(from, to, cursor));
    }

    private PaymentResult doCharge(ChargeRequest request) {
        acquireAdvisoryLock("mock_psp:payment:" + request.paymentId());
        Instant now = nowMicros();
        Optional<TxRow> existingActive = findActiveTransaction("PAYMENT", request.paymentId());
        if (existingActive.isPresent()) {
            PaymentResult existing = toPaymentResult(resolveIfDue(existingActive.get(), now));
            recordCall("CHARGE", request.paymentId(), paymentOutcomeLabel(existing), now);
            return existing;
        }

        MockPspTokenBehavior behavior = MockPspTokenBehavior.fromToken(request.paymentMethodToken());
        PaymentResult result = switch (behavior) {
            case UNRECOGNIZED -> new PaymentResult.Failed(PaymentFailureCode.INVALID_PAYMENT_METHOD, null);
            case TIMEOUT_NOT_CHARGED -> new PaymentResult.Indeterminate(IndeterminateReason.TIMEOUT);
            case DECLINED -> insertFailedPayment(request, PaymentFailureCode.CARD_DECLINED, behavior, now);
            case INSUFFICIENT_FUNDS -> insertFailedPayment(request, PaymentFailureCode.INSUFFICIENT_FUNDS, behavior, now);
            case PROCESSING_SUCCESS -> insertProcessingPayment(
                    request, behavior, now.plus(PROCESSING_DELAY), "SUCCEEDED", null, now);
            case PROCESSING_DECLINED -> insertProcessingPayment(
                    request, behavior, now.plus(PROCESSING_DELAY), "FAILED",
                    PaymentFailureCode.CARD_DECLINED.name(), now);
            case WEBHOOK_DELAYED -> {
                String txId = newId("mpt_");
                insertTransaction(txId, "PAYMENT", request.paymentId(), null,
                        request.amountMinor(), request.currency(), "PROCESSING", null,
                        DEFAULT_CARD_BRAND, DEFAULT_CARD_LAST4, behavior.name(),
                        now.plus(WEBHOOK_DELAY), "SUCCEEDED", null, null, now);
                queuePaymentWebhook("payment.succeeded", request.paymentId(), txId,
                        request.amountMinor(), request.currency(), now.plus(WEBHOOK_DELAY),
                        now.plus(WEBHOOK_DELAY), now);
                yield new PaymentResult.Indeterminate(IndeterminateReason.TIMEOUT);
            }
            case TIMEOUT_CHARGED -> {
                String txId = newId("mpt_");
                insertTransaction(txId, "PAYMENT", request.paymentId(), null,
                        request.amountMinor(), request.currency(), "SUCCEEDED", null,
                        DEFAULT_CARD_BRAND, DEFAULT_CARD_LAST4, behavior.name(),
                        null, null, null, now, now);
                yield new PaymentResult.Indeterminate(IndeterminateReason.TIMEOUT);
            }
            case WEBHOOK_AMOUNT_MISMATCH -> {
                String txId = newId("mpt_");
                insertTransaction(txId, "PAYMENT", request.paymentId(), null,
                        request.amountMinor(), request.currency(), "SUCCEEDED", null,
                        DEFAULT_CARD_BRAND, DEFAULT_CARD_LAST4, behavior.name(),
                        null, null, null, now, now);
                long mismatchedAmount = Math.max(1L, request.amountMinor() - 100L);
                queuePaymentWebhook("payment.succeeded", request.paymentId(), txId,
                        mismatchedAmount, request.currency(), now, now, now);
                yield new PaymentResult.Indeterminate(IndeterminateReason.TIMEOUT);
            }
            case WEBHOOK_DUPLICATE -> {
                PaymentResult.Succeeded succeeded = insertSucceededPayment(request, behavior, now);
                String eventId = newId("evt_");
                String payload = paymentWebhookJson(eventId, "payment.succeeded", request.paymentId(),
                        succeeded.transactionId(), request.amountMinor(), request.currency(), now, null);
                for (int i = 0; i < 3; i++) {
                    insertWebhookDelivery(newId("whd_"), eventId, "payment.succeeded", payload, now, now);
                }
                yield succeeded;
            }
            case WEBHOOK_OUT_OF_ORDER -> {
                PaymentResult.Succeeded succeeded = insertSucceededPayment(request, behavior, now);
                queuePaymentWebhook("payment.succeeded", request.paymentId(), succeeded.transactionId(),
                        request.amountMinor(), request.currency(), now, now, now);
                String failedEventId = newId("evt_");
                String failedPayload = paymentWebhookJson(failedEventId, "payment.failed", request.paymentId(),
                        succeeded.transactionId(), request.amountMinor(), request.currency(), now,
                        PaymentFailureCode.CARD_DECLINED.name());
                insertWebhookDelivery(newId("whd_"), failedEventId, "payment.failed", failedPayload,
                        now.plusSeconds(1), now);
                yield succeeded;
            }
            case SUCCESS -> {
                PaymentResult.Succeeded succeeded = insertSucceededPayment(request, behavior, now);
                queuePaymentWebhook("payment.succeeded", request.paymentId(), succeeded.transactionId(),
                        request.amountMinor(), request.currency(), now, now, now);
                yield succeeded;
            }
            case REFUND_FAIL_TWICE,
                    REFUND_FAIL_ALWAYS,
                    REFUND_TIMEOUT_REFUNDED,
                    REFUND_PROCESSING,
                    RECON_MISSING_LOCAL,
                    RECON_MISSING_PSP,
                    RECON_AMOUNT_MISMATCH,
                    RECON_STATUS_MISMATCH -> insertSucceededPayment(request, behavior, now);
        };

        recordCall("CHARGE", request.paymentId(), paymentOutcomeLabel(result), now);
        return result;
    }

    private PaymentResult doQueryPayment(PaymentQuery query) {
        Instant now = nowMicros();
        Optional<TxRow> row = query.transactionId() != null
                ? findTransactionById(query.transactionId())
                : findLatestTransaction("PAYMENT", query.paymentId());

        PaymentResult result;
        if (row.isEmpty()) {
            result = new PaymentResult.NotFound();
        } else {
            result = toPaymentResult(resolveIfDue(row.get(), now));
        }
        recordCall("QUERY_PAYMENT", query.paymentId(), paymentOutcomeLabel(result), now);
        return result;
    }

    private RefundResult doRefund(RefundRequest request) {
        acquireAdvisoryLock("mock_psp:refund:" + request.paymentTransactionId());
        Instant now = nowMicros();

        Optional<TxRow> parentOpt = findTransactionById(request.paymentTransactionId());
        if (parentOpt.isEmpty()
                || !"PAYMENT".equals(parentOpt.get().kind())
                || !"SUCCEEDED".equals(parentOpt.get().status())
                || !parentOpt.get().merchantReference().equals(request.paymentId())
                || parentOpt.get().amountMinor() != request.amountMinor()
                || !parentOpt.get().currency().equals(request.currency())) {
            RefundResult failed = new RefundResult.Failed(RefundFailureCode.INVALID_REQUEST);
            recordCall("REFUND", request.refundId(), refundOutcomeLabel(failed), now);
            return failed;
        }

        Optional<TxRow> existingByRefundId = findActiveTransaction("REFUND", request.refundId());
        if (existingByRefundId.isPresent()) {
            TxRow existingRow = existingByRefundId.get();
            if (!request.paymentTransactionId().equals(existingRow.parentTransactionId())) {
                RefundResult failed = new RefundResult.Failed(RefundFailureCode.INVALID_REQUEST);
                recordCall("REFUND", request.refundId(), refundOutcomeLabel(failed), now);
                return failed;
            }
            RefundResult existing = toRefundResult(resolveIfDue(existingRow, now));
            recordCall("REFUND", request.refundId(), refundOutcomeLabel(existing), now);
            return existing;
        }

        // Another refundId on a payment that already has an active or succeeded refund is rejected.
        Optional<TxRow> existingByPayment = findActiveRefundByParent(request.paymentTransactionId());
        if (existingByPayment.isPresent()) {
            RefundResult failed = new RefundResult.Failed(RefundFailureCode.INVALID_REQUEST);
            recordCall("REFUND", request.refundId(), refundOutcomeLabel(failed), now);
            return failed;
        }

        TxRow parent = parentOpt.get();
        OptionalInt overrideFailures = control.refundFailureCountOverride(request.paymentId());
        if (overrideFailures.isPresent()) {
            long failedAttempts = countFailedRefunds(parent.transactionId());
            if (failedAttempts < overrideFailures.getAsInt()) {
                RefundResult failed = insertFailedRefund(request, now);
                recordCall("REFUND", request.refundId(), refundOutcomeLabel(failed), now);
                return failed;
            }
            RefundResult succeeded = insertSucceededRefund(request, now);
            recordCall("REFUND", request.refundId(), refundOutcomeLabel(succeeded), now);
            return succeeded;
        }

        MockPspTokenBehavior parentBehavior = parseBehavior(parent.behavior());
        RefundResult result = switch (parentBehavior) {
            case REFUND_FAIL_ALWAYS -> insertFailedRefund(request, now);
            case REFUND_FAIL_TWICE -> {
                long failedAttempts = countFailedRefunds(parent.transactionId());
                if (failedAttempts < 2) {
                    yield insertFailedRefund(request, now);
                }
                yield insertSucceededRefund(request, now);
            }
            case REFUND_TIMEOUT_REFUNDED -> {
                insertSucceededRefund(request, now);
                yield new RefundResult.Indeterminate(IndeterminateReason.TIMEOUT);
            }
            case REFUND_PROCESSING -> {
                String refundTxId = newId("mrf_");
                insertTransaction(refundTxId, "REFUND", request.refundId(), request.paymentTransactionId(),
                        request.amountMinor(), request.currency(), "PROCESSING", null,
                        null, null, parentBehavior.name(),
                        now.plus(REFUND_PROCESSING_DELAY), "SUCCEEDED", null, null, now);
                yield new RefundResult.Processing(refundTxId);
            }
            default -> insertSucceededRefund(request, now);
        };

        recordCall("REFUND", request.refundId(), refundOutcomeLabel(result), now);
        return result;
    }

    private RefundResult doQueryRefund(RefundQuery query) {
        Instant now = nowMicros();
        // Resolve authoritatively by refundId with precedence: SUCCEEDED > PROCESSING > latest FAILED.
        // providerRefundId is only a fallback hint so an earlier failed attempt never hides a newer success.
        Optional<TxRow> row = findRefundByPriority(query.refundId());
        if (row.isEmpty() && query.providerRefundId() != null) {
            row = findTransactionById(query.providerRefundId());
        }

        RefundResult result;
        if (row.isEmpty()) {
            result = new RefundResult.NotFound();
        } else {
            result = toRefundResult(resolveIfDue(row.get(), now));
        }
        recordCall("QUERY_REFUND", query.refundId(), refundOutcomeLabel(result), now);
        return result;
    }

    private SettlementPage doFetchSettlementRecords(Instant from, Instant to, String cursor) {
        Instant now = nowMicros();
        resolveAllDueProcessing(now);
        int pageSize = control.settlementPageSize();
        CursorKey after = parseCursor(cursor);

        List<TxRow> rows;
        if (after == null) {
            rows = jdbcClient.sql("""
                    SELECT * FROM mercato_mock_psp.transactions
                    WHERE status IN ('SUCCEEDED', 'FAILED')
                      AND processed_at IS NOT NULL
                      AND processed_at >= :from
                      AND processed_at < :to
                    ORDER BY processed_at ASC, transaction_id ASC
                    LIMIT :limit
                    """)
                    .param("from", toOffsetDateTime(from))
                    .param("to", toOffsetDateTime(to))
                    .param("limit", pageSize + 1)
                    .query(MockPspPaymentGateway::mapTxRow)
                    .list();
        } else {
            rows = jdbcClient.sql("""
                    SELECT * FROM mercato_mock_psp.transactions
                    WHERE status IN ('SUCCEEDED', 'FAILED')
                      AND processed_at IS NOT NULL
                      AND processed_at >= :from
                      AND processed_at < :to
                      AND (processed_at, transaction_id) > (:afterTime, :afterId)
                    ORDER BY processed_at ASC, transaction_id ASC
                    LIMIT :limit
                    """)
                    .param("from", toOffsetDateTime(from))
                    .param("to", toOffsetDateTime(to))
                    .param("afterTime", toOffsetDateTime(after.processedAt()))
                    .param("afterId", after.transactionId())
                    .param("limit", pageSize + 1)
                    .query(MockPspPaymentGateway::mapTxRow)
                    .list();
        }

        boolean hasMore = rows.size() > pageSize;
        List<TxRow> pageRows = hasMore ? rows.subList(0, pageSize) : rows;
        List<SettlementRecord> records = new ArrayList<>(pageRows.size());
        for (TxRow tx : pageRows) {
            MockPspTokenBehavior behavior = parseBehavior(tx.behavior());
            if ("PAYMENT".equals(tx.kind()) && behavior == MockPspTokenBehavior.RECON_MISSING_PSP) {
                continue;
            }
            long amount = ("PAYMENT".equals(tx.kind()) && behavior == MockPspTokenBehavior.RECON_AMOUNT_MISMATCH)
                    ? tx.amountMinor() + 100L
                    : tx.amountMinor();
            SettlementRecord.Status status = ("PAYMENT".equals(tx.kind())
                    && behavior == MockPspTokenBehavior.RECON_STATUS_MISMATCH)
                    ? SettlementRecord.Status.FAILED
                    : SettlementRecord.Status.valueOf(tx.status());
            records.add(new SettlementRecord(
                    SettlementRecord.Kind.valueOf(tx.kind()),
                    tx.transactionId(),
                    tx.merchantReference(),
                    amount,
                    tx.currency(),
                    status,
                    tx.processedAt()));
            if ("PAYMENT".equals(tx.kind()) && behavior == MockPspTokenBehavior.RECON_MISSING_LOCAL) {
                records.add(new SettlementRecord(
                        SettlementRecord.Kind.PAYMENT,
                        "mpt_extra_" + tx.transactionId(),
                        "pay_missing_local_" + tx.merchantReference(),
                        tx.amountMinor(),
                        tx.currency(),
                        SettlementRecord.Status.SUCCEEDED,
                        tx.processedAt()));
            }
        }

        String nextCursor = null;
        if (hasMore && !pageRows.isEmpty()) {
            TxRow last = pageRows.getLast();
            nextCursor = formatCursor(last.processedAt(), last.transactionId());
        }
        recordCall("FETCH_SETTLEMENT", null, "SUCCEEDED", now);
        return new SettlementPage(records, nextCursor);
    }

    private PaymentResult.Succeeded insertSucceededPayment(
            ChargeRequest request, MockPspTokenBehavior behavior, Instant now) {
        String txId = newId("mpt_");
        insertTransaction(txId, "PAYMENT", request.paymentId(), null,
                request.amountMinor(), request.currency(), "SUCCEEDED", null,
                DEFAULT_CARD_BRAND, DEFAULT_CARD_LAST4, behavior.name(),
                null, null, null, now, now);
        return new PaymentResult.Succeeded(
                txId, request.amountMinor(), request.currency(), now,
                new CardSummary(DEFAULT_CARD_BRAND, DEFAULT_CARD_LAST4));
    }

    private PaymentResult.Failed insertFailedPayment(
            ChargeRequest request, PaymentFailureCode failureCode, MockPspTokenBehavior behavior, Instant now) {
        String txId = newId("mpt_");
        insertTransaction(txId, "PAYMENT", request.paymentId(), null,
                request.amountMinor(), request.currency(), "FAILED", failureCode.name(),
                DEFAULT_CARD_BRAND, DEFAULT_CARD_LAST4, behavior.name(),
                null, null, null, now, now);
        return new PaymentResult.Failed(failureCode, txId);
    }

    private PaymentResult.Processing insertProcessingPayment(
            ChargeRequest request,
            MockPspTokenBehavior behavior,
            Instant resolveAt,
            String resolvedStatus,
            String resolvedFailureCode,
            Instant now) {
        String txId = newId("mpt_");
        insertTransaction(txId, "PAYMENT", request.paymentId(), null,
                request.amountMinor(), request.currency(), "PROCESSING", null,
                DEFAULT_CARD_BRAND, DEFAULT_CARD_LAST4, behavior.name(),
                resolveAt, resolvedStatus, resolvedFailureCode, null, now);
        return new PaymentResult.Processing(txId);
    }

    private RefundResult.Succeeded insertSucceededRefund(RefundRequest request, Instant now) {
        String refundTxId = newId("mrf_");
        insertTransaction(refundTxId, "REFUND", request.refundId(), request.paymentTransactionId(),
                request.amountMinor(), request.currency(), "SUCCEEDED", null,
                null, null, null, null, null, null, now, now);
        return new RefundResult.Succeeded(refundTxId, request.amountMinor(), request.currency(), now);
    }

    private RefundResult.Failed insertFailedRefund(RefundRequest request, Instant now) {
        String refundTxId = newId("mrf_");
        insertTransaction(refundTxId, "REFUND", request.refundId(), request.paymentTransactionId(),
                request.amountMinor(), request.currency(), "FAILED", RefundFailureCode.PROVIDER_REJECTED.name(),
                null, null, null, null, null, null, now, now);
        return new RefundResult.Failed(RefundFailureCode.PROVIDER_REJECTED);
    }

    private void insertTransaction(
            String transactionId,
            String kind,
            String merchantReference,
            String parentTransactionId,
            long amountMinor,
            String currency,
            String status,
            String failureCode,
            String cardBrand,
            String cardLast4,
            String behavior,
            Instant resolveAt,
            String resolvedStatus,
            String resolvedFailureCode,
            Instant processedAt,
            Instant now) {
        jdbcClient.sql("""
                INSERT INTO mercato_mock_psp.transactions (
                    transaction_id, kind, merchant_reference, parent_transaction_id,
                    amount_minor, currency, status, failure_code,
                    card_brand, card_last4, behavior,
                    resolve_at, resolved_status, resolved_failure_code,
                    processed_at, created_at, updated_at
                ) VALUES (
                    :transactionId, :kind, :merchantReference, :parentTransactionId,
                    :amountMinor, :currency, :status, :failureCode,
                    :cardBrand, :cardLast4, :behavior,
                    :resolveAt, :resolvedStatus, :resolvedFailureCode,
                    :processedAt, :createdAt, :updatedAt
                )
                """)
                .param("transactionId", transactionId)
                .param("kind", kind)
                .param("merchantReference", merchantReference)
                .param("parentTransactionId", parentTransactionId)
                .param("amountMinor", amountMinor)
                .param("currency", currency)
                .param("status", status)
                .param("failureCode", failureCode)
                .param("cardBrand", cardBrand)
                .param("cardLast4", cardLast4)
                .param("behavior", behavior)
                .param("resolveAt", toOffsetDateTime(resolveAt))
                .param("resolvedStatus", resolvedStatus)
                .param("resolvedFailureCode", resolvedFailureCode)
                .param("processedAt", toOffsetDateTime(processedAt))
                .param("createdAt", toOffsetDateTime(now))
                .param("updatedAt", toOffsetDateTime(now))
                .update();
    }

    private void acquireAdvisoryLock(String lockKey) {
        jdbcClient.sql("SELECT pg_advisory_xact_lock(hashtextextended(:lockKey, 0))")
                .param("lockKey", lockKey)
                .query()
                .singleRow();
    }

    private void resolveAllDueProcessing(Instant now) {
        jdbcClient.sql("""
                UPDATE mercato_mock_psp.transactions
                SET status = resolved_status,
                    failure_code = resolved_failure_code,
                    processed_at = resolve_at,
                    resolve_at = NULL,
                    resolved_status = NULL,
                    resolved_failure_code = NULL,
                    updated_at = :now
                WHERE status = 'PROCESSING'
                  AND resolve_at IS NOT NULL
                  AND resolved_status IS NOT NULL
                  AND resolve_at <= :now
                  AND (behavior IS NULL OR behavior <> :webhookDelayed)
                """)
                .param("now", toOffsetDateTime(now))
                .param("webhookDelayed", MockPspTokenBehavior.WEBHOOK_DELAYED.name())
                .update();
    }

    private TxRow resolveIfDue(TxRow row, Instant now) {
        if (!"PROCESSING".equals(row.status())
                || row.resolveAt() == null
                || row.resolvedStatus() == null
                || now.isBefore(row.resolveAt())) {
            return row;
        }
        // tok_mock_webhook_delayed stays PROCESSING on queryPayment until webhook or MockPspControl resolves it.
        if (MockPspTokenBehavior.WEBHOOK_DELAYED.name().equals(row.behavior())) {
            return row;
        }
        Instant processedAt = row.resolveAt();
        jdbcClient.sql("""
                UPDATE mercato_mock_psp.transactions
                SET status = :resolvedStatus,
                    failure_code = :resolvedFailureCode,
                    processed_at = :processedAt,
                    resolve_at = NULL,
                    resolved_status = NULL,
                    resolved_failure_code = NULL,
                    updated_at = :now
                WHERE transaction_id = :transactionId AND status = 'PROCESSING'
                """)
                .param("resolvedStatus", row.resolvedStatus())
                .param("resolvedFailureCode", row.resolvedFailureCode())
                .param("processedAt", toOffsetDateTime(processedAt))
                .param("now", toOffsetDateTime(now))
                .param("transactionId", row.transactionId())
                .update();
        return findTransactionById(row.transactionId()).orElse(row);
    }

    private Optional<TxRow> findTransactionById(String transactionId) {
        return jdbcClient.sql("SELECT * FROM mercato_mock_psp.transactions WHERE transaction_id = :id")
                .param("id", transactionId)
                .query(MockPspPaymentGateway::mapTxRow)
                .optional();
    }

    private Optional<TxRow> findRefundByPriority(String refundId) {
        return jdbcClient.sql("""
                SELECT * FROM mercato_mock_psp.transactions
                WHERE kind = 'REFUND' AND merchant_reference = :merchantReference
                ORDER BY CASE status
                    WHEN 'SUCCEEDED' THEN 0
                    WHEN 'PROCESSING' THEN 1
                    ELSE 2
                END ASC, created_at DESC, transaction_id DESC
                LIMIT 1
                """)
                .param("merchantReference", refundId)
                .query(MockPspPaymentGateway::mapTxRow)
                .optional();
    }

    private Optional<TxRow> findActiveTransaction(String kind, String merchantReference) {
        return jdbcClient.sql("""
                SELECT * FROM mercato_mock_psp.transactions
                WHERE kind = :kind AND merchant_reference = :merchantReference
                  AND status IN ('PROCESSING', 'SUCCEEDED')
                """)
                .param("kind", kind)
                .param("merchantReference", merchantReference)
                .query(MockPspPaymentGateway::mapTxRow)
                .optional();
    }

    private Optional<TxRow> findActiveRefundByParent(String parentTransactionId) {
        return jdbcClient.sql("""
                SELECT * FROM mercato_mock_psp.transactions
                WHERE kind = 'REFUND' AND parent_transaction_id = :parentTransactionId
                  AND status IN ('PROCESSING', 'SUCCEEDED')
                """)
                .param("parentTransactionId", parentTransactionId)
                .query(MockPspPaymentGateway::mapTxRow)
                .optional();
    }

    private Optional<TxRow> findLatestTransaction(String kind, String merchantReference) {
        return jdbcClient.sql("""
                SELECT * FROM mercato_mock_psp.transactions
                WHERE kind = :kind AND merchant_reference = :merchantReference
                ORDER BY created_at DESC, transaction_id DESC
                LIMIT 1
                """)
                .param("kind", kind)
                .param("merchantReference", merchantReference)
                .query(MockPspPaymentGateway::mapTxRow)
                .optional();
    }

    private long countFailedRefunds(String parentTransactionId) {
        Long count = jdbcClient.sql("""
                SELECT count(*) FROM mercato_mock_psp.transactions
                WHERE kind = 'REFUND' AND parent_transaction_id = :parentTransactionId AND status = 'FAILED'
                """)
                .param("parentTransactionId", parentTransactionId)
                .query(Long.class)
                .single();
        return count == null ? 0L : count;
    }

    private void recordCall(String operation, String merchantReference, String outcome, Instant now) {
        jdbcClient.sql("""
                INSERT INTO mercato_mock_psp.calls (operation, merchant_reference, outcome, created_at)
                VALUES (:operation, :merchantReference, :outcome, :createdAt)
                """)
                .param("operation", operation)
                .param("merchantReference", merchantReference)
                .param("outcome", outcome)
                .param("createdAt", toOffsetDateTime(now))
                .update();
    }

    private void queuePaymentWebhook(
            String eventType,
            String paymentId,
            String transactionId,
            long amountMinor,
            String currency,
            Instant processedAt,
            Instant nextAttemptAt,
            Instant now) {
        String eventId = newId("evt_");
        String payload = paymentWebhookJson(
                eventId, eventType, paymentId, transactionId, amountMinor, currency, processedAt, null);
        insertWebhookDelivery(newId("whd_"), eventId, eventType, payload, nextAttemptAt, now);
    }

    private void insertWebhookDelivery(
            String deliveryId,
            String eventId,
            String eventType,
            String payloadJson,
            Instant nextAttemptAt,
            Instant now) {
        jdbcClient.sql("""
                INSERT INTO mercato_mock_psp.webhook_deliveries (
                    delivery_id, event_id, event_type, payload_json, status,
                    attempt_count, next_attempt_at, created_at, updated_at
                ) VALUES (
                    :deliveryId, :eventId, :eventType, :payloadJson, 'PENDING',
                    0, :nextAttemptAt, :createdAt, :updatedAt
                )
                """)
                .param("deliveryId", deliveryId)
                .param("eventId", eventId)
                .param("eventType", eventType)
                .param("payloadJson", payloadJson)
                .param("nextAttemptAt", toOffsetDateTime(nextAttemptAt))
                .param("createdAt", toOffsetDateTime(now))
                .param("updatedAt", toOffsetDateTime(now))
                .update();
    }

    private static String paymentWebhookJson(
            String eventId,
            String eventType,
            String paymentId,
            String transactionId,
            long amountMinor,
            String currency,
            Instant processedAt,
            String failureCode) {
        StringBuilder sb = new StringBuilder(192);
        sb.append("{\"eventId\":\"").append(eventId)
                .append("\",\"type\":\"").append(eventType)
                .append("\",\"paymentId\":\"").append(paymentId)
                .append("\",\"transactionId\":\"").append(transactionId)
                .append("\",\"amountMinor\":").append(amountMinor)
                .append(",\"currency\":\"").append(currency)
                .append("\",\"processedAt\":\"").append(processedAt).append("\"");
        if (failureCode != null) {
            sb.append(",\"failureCode\":\"").append(failureCode).append("\"");
        }
        sb.append("}");
        return sb.toString();
    }

    private static PaymentResult toPaymentResult(TxRow row) {
        return switch (row.status()) {
            case "SUCCEEDED" -> new PaymentResult.Succeeded(
                    row.transactionId(),
                    row.amountMinor(),
                    row.currency(),
                    row.processedAt(),
                    new CardSummary(row.cardBrand(), row.cardLast4()));
            case "FAILED" -> new PaymentResult.Failed(
                    row.failureCode() != null
                            ? PaymentFailureCode.valueOf(row.failureCode())
                            : PaymentFailureCode.PROVIDER_REJECTED,
                    row.transactionId());
            case "PROCESSING" -> new PaymentResult.Processing(row.transactionId());
            default -> new PaymentResult.Indeterminate(IndeterminateReason.UNEXPECTED);
        };
    }

    private static RefundResult toRefundResult(TxRow row) {
        return switch (row.status()) {
            case "SUCCEEDED" -> new RefundResult.Succeeded(
                    row.transactionId(),
                    row.amountMinor(),
                    row.currency(),
                    row.processedAt());
            case "FAILED" -> new RefundResult.Failed(
                    row.failureCode() != null
                            ? RefundFailureCode.valueOf(row.failureCode())
                            : RefundFailureCode.PROVIDER_REJECTED);
            case "PROCESSING" -> new RefundResult.Processing(row.transactionId());
            default -> new RefundResult.Indeterminate(IndeterminateReason.UNEXPECTED);
        };
    }

    private static String paymentOutcomeLabel(PaymentResult result) {
        return switch (result) {
            case PaymentResult.Succeeded _ -> "SUCCEEDED";
            case PaymentResult.Failed _ -> "FAILED";
            case PaymentResult.Processing _ -> "PROCESSING";
            case PaymentResult.NotFound _ -> "NOT_FOUND";
            case PaymentResult.Indeterminate _ -> "INDETERMINATE";
        };
    }

    private static String refundOutcomeLabel(RefundResult result) {
        return switch (result) {
            case RefundResult.Succeeded _ -> "SUCCEEDED";
            case RefundResult.Failed _ -> "FAILED";
            case RefundResult.Processing _ -> "PROCESSING";
            case RefundResult.NotFound _ -> "NOT_FOUND";
            case RefundResult.Indeterminate _ -> "INDETERMINATE";
        };
    }

    private static MockPspTokenBehavior parseBehavior(String behavior) {
        if (behavior == null) {
            return MockPspTokenBehavior.SUCCESS;
        }
        try {
            return MockPspTokenBehavior.valueOf(behavior);
        } catch (IllegalArgumentException ex) {
            return MockPspTokenBehavior.SUCCESS;
        }
    }

    private String newId(String prefix) {
        return prefix + idGenerator.generate().toString().replace("-", "");
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static OffsetDateTime toOffsetDateTime(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime odt = rs.getObject(column, OffsetDateTime.class);
        return odt == null ? null : odt.toInstant();
    }

    private static String formatCursor(Instant processedAt, String transactionId) {
        long epochMicros = processedAt.getEpochSecond() * 1_000_000L + processedAt.getNano() / 1_000L;
        return epochMicros + ":" + transactionId;
    }

    private static CursorKey parseCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        int sep = cursor.indexOf(':');
        if (sep <= 0 || sep >= cursor.length() - 1) {
            throw new IllegalArgumentException("Invalid settlement cursor");
        }
        long epochMicros = Long.parseLong(cursor.substring(0, sep));
        Instant processedAt = Instant.ofEpochSecond(
                Math.floorDiv(epochMicros, 1_000_000L),
                Math.floorMod(epochMicros, 1_000_000L) * 1_000L);
        return new CursorKey(processedAt, cursor.substring(sep + 1));
    }

    private static TxRow mapTxRow(ResultSet rs, int rowNum) throws SQLException {
        return new TxRow(
                rs.getString("transaction_id"),
                rs.getString("kind"),
                rs.getString("merchant_reference"),
                rs.getString("parent_transaction_id"),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                rs.getString("status"),
                rs.getString("failure_code"),
                rs.getString("card_brand"),
                rs.getString("card_last4"),
                rs.getString("behavior"),
                toInstant(rs, "resolve_at"),
                rs.getString("resolved_status"),
                rs.getString("resolved_failure_code"),
                toInstant(rs, "processed_at"));
    }

    private record CursorKey(Instant processedAt, String transactionId) {
    }

    private record TxRow(
            String transactionId,
            String kind,
            String merchantReference,
            String parentTransactionId,
            long amountMinor,
            String currency,
            String status,
            String failureCode,
            String cardBrand,
            String cardLast4,
            String behavior,
            Instant resolveAt,
            String resolvedStatus,
            String resolvedFailureCode,
            Instant processedAt) {
    }
}
