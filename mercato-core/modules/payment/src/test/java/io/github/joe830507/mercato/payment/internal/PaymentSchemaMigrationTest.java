package io.github.joe830507.mercato.payment.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Verifies {@code V2__create_payment_tables.sql} constraints, triggers, immutability guards, and zero SQL
 * {@code NOW()}/{@code CURRENT_TIMESTAMP} usage (PAY-QA-17).
 */
@Testcontainers
class PaymentSchemaMigrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    private static final Instant T0 = Instant.parse("2027-01-02T02:00:00.123456Z");
    private static final String HASH_A = "a".repeat(64);
    private static final Pattern SQL_CLOCK_FN = Pattern.compile("\\b(NOW\\s*\\(|CURRENT_TIMESTAMP)\\b", Pattern.CASE_INSENSITIVE);

    @BeforeAll
    static void migrate() {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas("mercato_payment")
                .locations("classpath:db/migration/payment")
                .validateMigrationNaming(true)
                .load()
                .migrate();
    }

    @Test
    void migrationFilesAndSchemaContainZeroNowOrTimestampDefaults() throws Exception {
        for (String path : List.of(
                "db/migration/payment/V2__create_payment_tables.sql",
                "mock-psp/migration/V1__init_mock_psp.sql")) {
            String sql = new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8);
            assertThat(SQL_CLOCK_FN.matcher(sql).find())
                    .as("Migration %s must not use NOW() or CURRENT_TIMESTAMP", path)
                    .isFalse();
        }

        try (Connection conn = connect();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("""
                     SELECT table_name, column_name, column_default
                     FROM information_schema.columns
                     WHERE table_schema = 'mercato_payment'
                       AND data_type = 'timestamp with time zone'
                       AND column_default IS NOT NULL
                     """)) {
            assertThat(rs.next()).as("No TIMESTAMPTZ column in mercato_payment may have a DEFAULT").isFalse();
        }
    }

    @Test
    void paymentConstraintsStateMachineAndPreventDeleteTriggersWork() throws Exception {
        try (Connection conn = connect()) {
            // TWD amount must be multiple of 100 (chk_payments_amount -> 23514)
            assertSqlState(conn, () -> insertPendingPayment(conn, "pay_bad_twd", "chk_1", "buyer_1", "key_twd", 1050L, "TWD"),
                    "23514");

            // Must start as PENDING (guard_payment trigger)
            assertThatThrownBy(() -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO mercato_payment.payments (
                            payment_id, checkout_id, buyer_id, idempotency_key, content_hash, provider,
                            amount_minor, currency, payment_deadline_at, status, failure_code,
                            query_count, next_query_at, created_at, updated_at
                        ) VALUES (?, ?, ?, ?, ?, 'mock', 10000, 'TWD', ?, 'FAILED', 'CARD_DECLINED', 0, NULL, ?, ?)
                        """)) {
                    ps.setString(1, "pay_start_failed");
                    ps.setString(2, "chk_1");
                    ps.setString(3, "buyer_1");
                    ps.setString(4, "key_start_failed");
                    ps.setString(5, HASH_A);
                    ps.setObject(6, utc(T0.plusSeconds(900)));
                    ps.setObject(7, utc(T0));
                    ps.setObject(8, utc(T0));
                    ps.executeUpdate();
                }
            }).isInstanceOf(SQLException.class).hasMessageContaining("must start as PENDING");

            // Valid PENDING insert
            insertPendingPayment(conn, "pay_ok_1", "chk_1", "buyer_1", "key_ok_1", 10000L, "TWD");

            // Duplicate (buyer_id, checkout_id, idempotency_key) -> 23505
            assertSqlState(conn, () -> insertPendingPayment(conn, "pay_ok_dup", "chk_1", "buyer_1", "key_ok_1", 10000L, "TWD"),
                    "23505");

            // Refund on non-SUCCEEDED payment is blocked by guard_refund
            assertThatThrownBy(() -> insertPendingRefund(conn, "rfd_early", "pay_ok_1", "chk_1", "ord_1", 10000L, "TWD"))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("has not succeeded");

            // Transition PENDING -> SUCCEEDED
            succeedPayment(conn, "pay_ok_1", "mpt_ok_1", T0.plusSeconds(1));

            // Fixed field (first_confirmed_at) cannot change
            assertThatThrownBy(() -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE mercato_payment.payments SET first_confirmed_at = ? WHERE payment_id = 'pay_ok_1'")) {
                    ps.setObject(1, utc(T0.plusSeconds(99)));
                    ps.executeUpdate();
                }
            }).isInstanceOf(SQLException.class).hasMessageContaining("fixed field cannot change");

            // SUCCEEDED -> FAILED is forbidden
            assertThatThrownBy(() -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE mercato_payment.payments
                        SET status = 'FAILED', failure_code = 'CARD_DECLINED',
                            first_confirmed_at = NULL, provider_processed_at = NULL
                        WHERE payment_id = 'pay_ok_1'
                        """)) {
                    ps.executeUpdate();
                }
            }).isInstanceOf(SQLException.class);

            // Partial refund violates composite FK fk_refunds_payment (23503)
            assertSqlState(conn, () -> insertPendingRefund(conn, "rfd_partial", "pay_ok_1", "chk_1", "ord_1", 5000L, "TWD"),
                    "23503");

            // Valid full refund
            insertPendingRefund(conn, "rfd_ok_1", "pay_ok_1", "chk_1", "ord_1", 10000L, "TWD");

            // Second refund for same payment violates uq_refunds_payment (23505)
            assertSqlState(conn, () -> insertPendingRefund(conn, "rfd_ok_2", "pay_ok_1", "chk_1", "ord_1", 10000L, "TWD"),
                    "23505");

            // DELETE and TRUNCATE on payments & refunds are blocked by prevent_mutation
            assertThatThrownBy(() -> execute(conn, "DELETE FROM mercato_payment.refunds WHERE refund_id = 'rfd_ok_1'"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("DELETE is not permitted");
            assertThatThrownBy(() -> execute(conn, "DELETE FROM mercato_payment.payments WHERE payment_id = 'pay_ok_1'"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("DELETE is not permitted");
            assertThatThrownBy(() -> execute(conn, "TRUNCATE mercato_payment.refunds"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("TRUNCATE is not permitted");
        }
    }

    @Test
    void refundStateMachineGuardEnforcesAll16Transitions() throws Exception {
        List<String> statuses = List.of("PENDING", "PROCESSING", "SUCCEEDED", "MANUAL_REVIEW");
        int checked = 0;
        try (Connection conn = connect()) {
            for (String from : statuses) {
                for (String to : statuses) {
                    checked++;
                    String suffix = from.toLowerCase() + "_to_" + to.toLowerCase();
                    String paymentId = "pay_rsm_" + suffix;
                    String refundId = "rfd_rsm_" + suffix;
                    insertPendingPayment(conn, paymentId, "chk_rsm_" + suffix, "buyer_rsm", "key_" + suffix, 10000L, "TWD");
                    succeedPayment(conn, paymentId, "mpt_rsm_" + suffix, T0.plusSeconds(1));
                    insertPendingRefund(conn, refundId, paymentId, "chk_rsm_" + suffix, "ord_rsm_" + suffix, 10000L, "TWD");

                    // Advance refund to the desired `from` state via valid transitions.
                    switch (from) {
                        case "PENDING" -> { }
                        case "PROCESSING" -> transitionRefundToProcessing(conn, refundId);
                        case "MANUAL_REVIEW" -> {
                            transitionRefundToProcessing(conn, refundId);
                            transitionRefundToManualReview(conn, refundId);
                        }
                        case "SUCCEEDED" -> transitionRefundToSucceeded(conn, refundId, "mrf_rsm_" + suffix);
                        default -> throw new IllegalStateException("Unexpected status: " + from);
                    }

                    boolean allowed = from.equals(to)
                            || ("PENDING".equals(from) && ("PROCESSING".equals(to) || "SUCCEEDED".equals(to)))
                            || ("PROCESSING".equals(from) && ("SUCCEEDED".equals(to) || "MANUAL_REVIEW".equals(to)))
                            || ("MANUAL_REVIEW".equals(from) && ("PROCESSING".equals(to) || "SUCCEEDED".equals(to)));

                    if (allowed) {
                        attemptRefundTransition(conn, refundId, from, to, "mrf_rsm_to_" + suffix);
                        try (PreparedStatement ps = conn.prepareStatement(
                                "SELECT status FROM mercato_payment.refunds WHERE refund_id = ?")) {
                            ps.setString(1, refundId);
                            try (ResultSet rs = ps.executeQuery()) {
                                assertThat(rs.next()).isTrue();
                                assertThat(rs.getString("status")).isEqualTo(to);
                            }
                        }
                    } else {
                        assertThatThrownBy(() -> attemptRefundTransition(conn, refundId, from, to, "mrf_rsm_to_" + suffix))
                                .as("Transition %s -> %s must be rejected by guard_refund", from, to)
                                .isInstanceOf(SQLException.class)
                                .hasMessageContaining("is not permitted");
                    }
                }
            }
        }
        assertThat(checked).isEqualTo(16);
    }

    private static void transitionRefundToProcessing(Connection conn, String refundId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE mercato_payment.refunds
                SET status = 'PROCESSING',
                    attempt_count = 1,
                    last_attempt_at = ?,
                    next_attempt_at = ?,
                    lease_token = ?,
                    updated_at = ?
                WHERE refund_id = ?
                """)) {
            ps.setObject(1, utc(T0.plusSeconds(10)));
            ps.setObject(2, utc(T0.plusSeconds(130)));
            ps.setObject(3, UUID.randomUUID());
            ps.setObject(4, utc(T0.plusSeconds(10)));
            ps.setString(5, refundId);
            ps.executeUpdate();
        }
    }

    private static void transitionRefundToManualReview(Connection conn, String refundId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE mercato_payment.refunds
                SET status = 'MANUAL_REVIEW',
                    auto_retry = false,
                    next_attempt_at = NULL,
                    lease_token = NULL,
                    last_failure_code = 'PROVIDER_REJECTED',
                    updated_at = ?
                WHERE refund_id = ?
                """)) {
            ps.setObject(1, utc(T0.plusSeconds(20)));
            ps.setString(2, refundId);
            ps.executeUpdate();
        }
    }

    private static void transitionRefundToSucceeded(Connection conn, String refundId, String providerRefundId)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE mercato_payment.refunds
                SET status = 'SUCCEEDED',
                    next_attempt_at = NULL,
                    lease_token = NULL,
                    settlement_method = 'PROVIDER',
                    provider_refund_id = ?,
                    provider_processed_at = ?,
                    completed_at = ?,
                    updated_at = ?
                WHERE refund_id = ?
                """)) {
            ps.setString(1, providerRefundId);
            ps.setObject(2, utc(T0.plusSeconds(30)));
            ps.setObject(3, utc(T0.plusSeconds(30)));
            ps.setObject(4, utc(T0.plusSeconds(30)));
            ps.setString(5, refundId);
            ps.executeUpdate();
        }
    }

    private static void attemptRefundTransition(
            Connection conn, String refundId, String from, String to, String providerRefundId) throws SQLException {
        if ("SUCCEEDED".equals(from) && !"SUCCEEDED".equals(to)) {
            // Keep immutable settlement columns unchanged so guard_refund hits the transition rule directly.
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE mercato_payment.refunds SET status = ?, updated_at = ? WHERE refund_id = ?")) {
                ps.setString(1, to);
                ps.setObject(2, utc(T0.plusSeconds(40)));
                ps.setString(3, refundId);
                ps.executeUpdate();
            }
            return;
        }
        switch (to) {
            case "PENDING" -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE mercato_payment.refunds
                        SET status = 'PENDING',
                            attempt_count = 0,
                            auto_retry = true,
                            next_attempt_at = ?,
                            lease_token = NULL,
                            updated_at = ?
                        WHERE refund_id = ?
                        """)) {
                    ps.setObject(1, utc(T0.plusSeconds(40)));
                    ps.setObject(2, utc(T0.plusSeconds(40)));
                    ps.setString(3, refundId);
                    ps.executeUpdate();
                }
            }
            case "PROCESSING" -> transitionRefundToProcessing(conn, refundId);
            case "MANUAL_REVIEW" -> transitionRefundToManualReview(conn, refundId);
            case "SUCCEEDED" -> {
                if ("SUCCEEDED".equals(from)) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE mercato_payment.refunds
                            SET review_reason = 'FAILED_AFTER_SUCCESS', updated_at = ?
                            WHERE refund_id = ?
                            """)) {
                        ps.setObject(1, utc(T0.plusSeconds(40)));
                        ps.setString(2, refundId);
                        ps.executeUpdate();
                    }
                } else {
                    transitionRefundToSucceeded(conn, refundId, providerRefundId);
                }
            }
            default -> throw new IllegalStateException("Unexpected target status: " + to);
        }
    }

    @Test
    void reconciliationImmutabilityAndDeferredReportCompletenessWork() throws Exception {
        try (Connection conn = connect()) {
            conn.setAutoCommit(false);

            // Insert RUNNING run
            insertRun(conn, "rcr_1", LocalDate.of(2027, 1, 1), "RUNNING");

            // Second RUNNING run for same provider & target_date violates uq_reconciliation_runs_running (23505)
            assertSqlState(conn, () -> insertRun(conn, "rcr_2", LocalDate.of(2027, 1, 1), "RUNNING"), "23505");
            conn.rollback();

            // Report claiming 1 discrepancy without inserting the discrepancy fails at COMMIT
            conn.setAutoCommit(false);
            insertRun(conn, "rcr_incomplete", LocalDate.of(2027, 1, 2), "RUNNING");
            insertReport(conn, "rcp_incomplete", "rcr_incomplete", LocalDate.of(2027, 1, 2), 1, 1);
            assertThatThrownBy(conn::commit)
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("has 0 lines, expected 1");
            conn.rollback();

            // Complete report with 1 discrepancy commits cleanly, and then UPDATE/DELETE are rejected
            conn.setAutoCommit(false);
            insertRun(conn, "rcr_complete", LocalDate.of(2027, 1, 3), "RUNNING");
            insertReport(conn, "rcp_complete", "rcr_complete", LocalDate.of(2027, 1, 3), 1, 1);
            insertMissingLocalDiscrepancy(conn, "rcd_1", "rcp_complete", 1, 1);
            conn.commit();

            conn.setAutoCommit(true);
            // Adding a 2nd discrepancy after report has discrepancy_count=1 violates CHECK (23514)
            assertSqlState(conn, () -> insertMissingLocalDiscrepancy(conn, "rcd_2", "rcp_complete", 2, 1), "23514");

            // Immutable tables reject UPDATE and DELETE
            assertThatThrownBy(() -> execute(conn,
                    "UPDATE mercato_payment.reconciliation_reports SET matched_count = 99 WHERE report_id = 'rcp_complete'"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("UPDATE is not permitted");
            assertThatThrownBy(() -> execute(conn,
                    "DELETE FROM mercato_payment.reconciliation_discrepancies WHERE discrepancy_id = 'rcd_1'"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("DELETE is not permitted");
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static void execute(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private static void insertPendingPayment(
            Connection conn, String paymentId, String checkoutId, String buyerId,
            String idempotencyKey, long amountMinor, String currency) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO mercato_payment.payments (
                    payment_id, checkout_id, buyer_id, idempotency_key, content_hash, provider,
                    amount_minor, currency, payment_deadline_at, status,
                    query_count, next_query_at, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, 'mock', ?, ?, ?, 'PENDING', 0, ?, ?, ?)
                """)) {
            ps.setString(1, paymentId);
            ps.setString(2, checkoutId);
            ps.setString(3, buyerId);
            ps.setString(4, idempotencyKey);
            ps.setString(5, HASH_A);
            ps.setLong(6, amountMinor);
            ps.setString(7, currency);
            ps.setObject(8, utc(T0.plusSeconds(900)));
            ps.setObject(9, utc(T0.plusSeconds(60)));
            ps.setObject(10, utc(T0));
            ps.setObject(11, utc(T0));
            ps.executeUpdate();
        }
    }

    private static void succeedPayment(Connection conn, String paymentId, String providerTxId, Instant confirmedAt)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE mercato_payment.payments
                SET status = 'SUCCEEDED',
                    provider_transaction_id = ?,
                    provider_processed_at = ?,
                    first_confirmed_at = ?,
                    next_query_at = NULL,
                    updated_at = ?
                WHERE payment_id = ?
                """)) {
            ps.setString(1, providerTxId);
            ps.setObject(2, utc(confirmedAt));
            ps.setObject(3, utc(confirmedAt));
            ps.setObject(4, utc(confirmedAt));
            ps.setString(5, paymentId);
            ps.executeUpdate();
        }
    }

    private static void insertPendingRefund(
            Connection conn, String refundId, String paymentId, String checkoutId, String orderId,
            long amountMinor, String currency) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO mercato_payment.refunds (
                    refund_id, payment_id, checkout_id, order_id, provider, amount_minor, currency,
                    reason_code, status, attempt_count, auto_retry, next_attempt_at, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 'mock', ?, ?, 'ORDER_CANCELLED', 'PENDING', 0, true, ?, ?, ?)
                """)) {
            ps.setString(1, refundId);
            ps.setString(2, paymentId);
            ps.setString(3, checkoutId);
            ps.setString(4, orderId);
            ps.setLong(5, amountMinor);
            ps.setString(6, currency);
            ps.setObject(7, utc(T0));
            ps.setObject(8, utc(T0));
            ps.setObject(9, utc(T0));
            ps.executeUpdate();
        }
    }

    private static void insertRun(Connection conn, String runId, LocalDate targetDate, String status)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO mercato_payment.reconciliation_runs (
                    run_id, provider, target_date, run_type, status, lease_token, lease_until, started_at
                ) VALUES (?, 'mock', ?, 'SCHEDULED', ?, ?, ?, ?)
                """)) {
            ps.setString(1, runId);
            ps.setObject(2, targetDate);
            ps.setString(3, status);
            ps.setObject(4, UUID.randomUUID());
            ps.setObject(5, utc(T0.plusSeconds(300)));
            ps.setObject(6, utc(T0));
            ps.executeUpdate();
        }
    }

    private static void insertReport(
            Connection conn, String reportId, String runId, LocalDate targetDate, int version, int discrepancyCount)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO mercato_payment.reconciliation_reports (
                    report_id, run_id, provider, target_date, report_version, run_type, currency,
                    local_payment_count, local_payment_amount_minor, local_refund_count, local_refund_amount_minor,
                    provider_payment_count, provider_payment_amount_minor, provider_refund_count, provider_refund_amount_minor,
                    matched_count, discrepancy_count, executed_at
                ) VALUES (?, ?, 'mock', ?, ?, 'SCHEDULED', 'TWD', 0, 0, 0, 0, 0, 0, 0, 0, 0, ?, ?)
                """)) {
            ps.setString(1, reportId);
            ps.setString(2, runId);
            ps.setObject(3, targetDate);
            ps.setInt(4, version);
            ps.setInt(5, discrepancyCount);
            ps.setObject(6, utc(T0));
            ps.executeUpdate();
        }
    }

    private static void insertMissingLocalDiscrepancy(
            Connection conn, String discrepancyId, String reportId, int lineNo, int total) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO mercato_payment.reconciliation_discrepancies (
                    discrepancy_id, report_id, line_no, discrepancy_total, discrepancy_type, record_kind,
                    provider_transaction_id, provider_amount_minor, provider_currency, provider_status, provider_processed_at
                ) VALUES (?, ?, ?, ?, 'MISSING_LOCAL', 'PAYMENT', 'mpt_extra_1', 10000, 'TWD', 'SUCCEEDED', ?)
                """)) {
            ps.setString(1, discrepancyId);
            ps.setString(2, reportId);
            ps.setInt(3, lineNo);
            ps.setInt(4, total);
            ps.setObject(5, utc(T0));
            ps.executeUpdate();
        }
    }

    @FunctionalInterface
    private interface SqlAction {
        void run() throws SQLException;
    }

    private static void assertSqlState(Connection conn, SqlAction action, String expectedState) throws SQLException {
        boolean autoCommit = conn.getAutoCommit();
        if (!autoCommit) {
            try (Statement st = conn.createStatement()) {
                st.execute("SAVEPOINT sp_expect_err");
            }
        }
        try {
            action.run();
            throw new AssertionError("Expected SQLState " + expectedState + " but statement succeeded");
        } catch (SQLException ex) {
            assertThat(ex.getSQLState()).isEqualTo(expectedState);
            if (!autoCommit) {
                try (Statement st = conn.createStatement()) {
                    st.execute("ROLLBACK TO SAVEPOINT sp_expect_err");
                }
            }
        }
    }
}
