package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Full-stack HTTP integration tests for OR4b buyer order list and detail endpoints
 * ({@code GET /api/v1/orders}, {@code GET /api/v1/orders/{orderId}}), covering ORD-QA-12,
 * ORD-QA-14, and ORD-QA-15.
 */
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "mercato.outbox.relay-scheduling-enabled=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.logging.export.otlp.enabled=false",
                "mercato.security.buyer.issuer-uri=" + TestTokens.BUYER_ISSUER,
                "mercato.security.staff.issuer-uri=" + TestTokens.STAFF_ISSUER,
                "mercato.security.authorization-source=database"
        }
)
@Import(TestTokens.Decoders.class)
class BuyerOrderIntegrationTest {

    private static final String ORDERS = "/api/v1/orders";
    private static final String ORDER_NO_ALPHABET = "23456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final AtomicInteger ORDER_NO_SEQ = new AtomicInteger(1000);
    private static final String VALID_HASH = "b".repeat(64);
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class CommitConfiguration {
        @Bean
        DisconnectManager transactionManager(DataSource dataSource) {
            return new DisconnectManager(dataSource);
        }
    }

    record Disconnect(String orderId, String trigger, boolean committed) {}

    static class DisconnectManager extends JdbcTransactionManager {
        volatile Disconnect fault;

        DisconnectManager(DataSource source) {
            super(source);
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            // Closing the pooled connection has already rolled back uncommitted work. A second
            // rollback on Hikari's closed proxy would replace the injected JDBC exception.
            Connection connection = DataSourceUtils.getConnection(obtainDataSource());
            try {
                if (!connection.isClosed()) {
                    super.doRollback(status);
                }
            } catch (SQLException ex) {
                throw new AssertionError(ex);
            } finally {
                DataSourceUtils.releaseConnection(connection, obtainDataSource());
            }
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            Disconnect target = fault;
            if (target == null || status.isReadOnly()) {
                super.doCommit(status);
                return;
            }
            Connection connection = DataSourceUtils.getConnection(obtainDataSource());
            try {
                // Only fault the transaction that just wrote the specified transition.
                try (var query = connection.prepareStatement("""
                        SELECT 1 FROM mercato_ordering.order_status_history
                         WHERE order_id = ? AND trigger_code = ? AND xmin = pg_current_xact_id()::xid
                        """)) {
                    query.setString(1, target.orderId());
                    query.setString(2, target.trigger());
                    if (!query.executeQuery().next()) {
                        super.doCommit(status);
                        return;
                    }
                }
                fault = null;
                if (target.committed()) {
                    super.doCommit(status);
                }
                connection.close();
                // Hikari's closed proxy loses the driver's SQLState. Inject it at JDBC translation.
                throw translateException("commit", new SQLException("SELECT 秘密名字 0912345678 秘密地址", "08006"));
            } catch (SQLException ex) {
                throw new AssertionError(ex);
            } finally {
                DataSourceUtils.releaseConnection(connection, obtainDataSource());
            }
        }
    }

    @Autowired
    DisconnectManager transactions;

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    DataSource dataSource;

    @Autowired
    ObjectMapper json;

    private record Buyer(String id, String token) {
    }

    private record SeededOrder(String orderId, String orderNo, String checkoutId) {
    }

    private Buyer activeBuyer() {
        String id = UUID.randomUUID().toString();
        new AccountRows(jdbc).create(id, "BUYER", "ACTIVE", "BUYER");
        return new Buyer(id, TestTokens.buyer(id, "BUYER"));
    }

    private static String nextOrderNo() {
        int seq = ORDER_NO_SEQ.getAndIncrement();
        char[] code = new char[6];
        int rem = seq;
        for (int i = 5; i >= 0; i--) {
            code[i] = ORDER_NO_ALPHABET.charAt(rem % ORDER_NO_ALPHABET.length());
            rem /= ORDER_NO_ALPHABET.length();
        }
        return "ORD-20270102-" + new String(code);
    }

    private static String newId(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace("-", "");
    }

    private SeededOrder seedOrder(
            String buyerId,
            Instant createdAt,
            String status,
            String recipientName,
            String recipientPhone,
            String recipientAddress,
            boolean staffCancelled
    ) {
        String requestId = newId("crq");
        String checkoutId = newId("chk");
        String orderId = newId("ord");
        String orderNo = nextOrderNo();
        Instant deadline = createdAt.plusSeconds(900);
        Instant paidAt = ("PAID".equals(status) || "SHIPPED".equals(status) || "CANCELLING".equals(status))
                ? createdAt.plusSeconds(60) : null;
        Instant shippedAt = "SHIPPED".equals(status) ? createdAt.plusSeconds(120) : null;
        String carrier = shippedAt != null ? "TCAT" : null;
        String tracking = shippedAt != null ? "TRK-0001" : null;
        long version = "PENDING_PAYMENT".equals(status) ? 1L
                : ("PAID".equals(status) ? 2L : ("CANCELLING".equals(status) ? 3L : 4L));

        jdbc.update("""
                INSERT INTO mercato_ordering.checkout_requests
                    (request_id, buyer_id, idempotency_key, content_hash, status, checkout_id,
                     result_status, result_body, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'COMPLETED', ?, 201, CAST('{"ok":true}' AS jsonb), ?, ?)
                """, requestId, buyerId, newId("idem"), VALID_HASH, checkoutId,
                Timestamp.from(createdAt), Timestamp.from(createdAt));

        jdbc.update("""
                INSERT INTO mercato_ordering.checkout_sessions
                    (checkout_id, request_id, status, items, currency,
                     subtotal_minor, shipping_fee_minor, discount_amount_minor, total_amount_minor,
                     payment_deadline_at, created_at, updated_at)
                VALUES (?, ?, 'ORDERED', CAST('[{"skuId":"sku_1"}]' AS jsonb), 'TWD',
                        128000, 0, 0, 128000, ?, ?, ?)
                """, checkoutId, requestId, Timestamp.from(deadline),
                Timestamp.from(createdAt), Timestamp.from(createdAt));

        jdbc.update("""
                INSERT INTO mercato_ordering.orders
                    (order_id, order_no, checkout_id, buyer_id, seller_id, status, version,
                     currency, subtotal_minor, shipping_fee_minor, discount_amount_minor, total_amount_minor,
                     payment_deadline_at, carrier, tracking_number, paid_at, shipped_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'sel_self_operated', ?, ?,
                        'TWD', 128000, 0, 0, 128000,
                        ?, ?, ?, ?, ?, ?, ?)
                """, orderId, orderNo, checkoutId, buyerId, status, version,
                Timestamp.from(deadline), carrier, tracking,
                paidAt == null ? null : Timestamp.from(paidAt),
                shippedAt == null ? null : Timestamp.from(shippedAt),
                Timestamp.from(createdAt), Timestamp.from(createdAt));

        jdbc.update("""
                INSERT INTO mercato_ordering.order_items
                    (order_id, sku_id, line_no, product_id, product_title, spec_name,
                     attributes, unit_price_minor, quantity, subtotal_minor)
                VALUES (?, 'sku_001', 1, 'prd_001', '無線耳機', '黑',
                        CAST('[{"name":"顏色","value":"黑"}]' AS jsonb), 64000, 2, 128000)
                """, orderId);

        jdbc.update("""
                INSERT INTO mercato_ordering.order_recipients
                    (order_id, recipient_name, phone, address, created_at)
                VALUES (?, ?, ?, ?, ?)
                """, orderId, recipientName, recipientPhone, recipientAddress, Timestamp.from(createdAt));

        jdbc.update("""
                INSERT INTO mercato_ordering.order_status_history
                    (order_id, order_version, from_status, to_status, trigger_code, actor_type, actor_id,
                     reason, correlation_id, occurred_at)
                VALUES (?, 1, NULL, 'PENDING_PAYMENT', 'CHECKOUT', 'BUYER', ?, NULL, 'corr-seed', ?)
                """, orderId, buyerId, Timestamp.from(createdAt));

        if (paidAt != null) {
            jdbc.update("""
                    INSERT INTO mercato_ordering.order_status_history
                        (order_id, order_version, from_status, to_status, trigger_code, actor_type, actor_id,
                         reason, correlation_id, occurred_at)
                    VALUES (?, 2, 'PENDING_PAYMENT', 'PAID', 'PAYMENT_CONFIRMED', 'PAYMENT', NULL, NULL, 'corr-seed', ?)
                    """, orderId, Timestamp.from(paidAt));
        }
        if ("CANCELLING".equals(status)) {
            if (staffCancelled) {
                jdbc.update("""
                        INSERT INTO mercato_ordering.order_status_history
                            (order_id, order_version, from_status, to_status, trigger_code, actor_type, actor_id,
                             reason, correlation_id, occurred_at)
                        VALUES (?, 3, 'PAID', 'CANCELLING', 'STAFF_CANCEL', 'STAFF', 'staff_secret_01',
                                'Secret internal staff reason', 'corr-seed', ?)
                        """, orderId, Timestamp.from(paidAt.plusSeconds(30)));
            } else {
                jdbc.update("""
                        INSERT INTO mercato_ordering.order_status_history
                            (order_id, order_version, from_status, to_status, trigger_code, actor_type, actor_id,
                             reason, correlation_id, occurred_at)
                        VALUES (?, 3, 'PAID', 'CANCELLING', 'BUYER_CANCEL', 'BUYER', ?,
                                'Want another color', 'corr-seed', ?)
                        """, orderId, buyerId, Timestamp.from(paidAt.plusSeconds(30)));
            }
        }
        if ("SHIPPED".equals(status)) {
            jdbc.update("""
                    INSERT INTO mercato_ordering.order_status_history
                        (order_id, order_version, from_status, to_status, trigger_code, actor_type, actor_id,
                         reason, correlation_id, occurred_at)
                    VALUES (?, 3, 'PAID', 'PREPARING', 'ACCEPT', 'STAFF', 'staff_01', NULL, 'corr-seed', ?)
                    """, orderId, Timestamp.from(paidAt.plusSeconds(30)));
            jdbc.update("""
                    INSERT INTO mercato_ordering.order_status_history
                        (order_id, order_version, from_status, to_status, trigger_code, actor_type, actor_id,
                         reason, correlation_id, occurred_at)
                    VALUES (?, 4, 'PREPARING', 'SHIPPED', 'SHIP', 'STAFF', 'staff_01', NULL, 'corr-seed', ?)
                    """, orderId, Timestamp.from(shippedAt));
        }
        return new SeededOrder(orderId, orderNo, checkoutId);
    }

    private HttpResponse<String> get(String path, String token) {
        try {
            var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
            if (token != null) {
                builder.header("Authorization", "Bearer " + token);
            }
            return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private JsonNode assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("application/problem+json");
        assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
        assertThat(response.headers().firstValue("X-Correlation-Id").orElse("")).isNotBlank();
        JsonNode body = json.readTree(response.body());
        assertThat(body.get("code").asString()).isEqualTo(code);
        assertThat(body.get("correlationId").asString()).isNotBlank();
        return body;
    }

    @Test
    void enforcesAuthenticationRealmAndAccountStatus() {
        // 401 unauthenticated
        assertProblem(get(ORDERS, null), 401, "UNAUTHENTICATED");
        assertProblem(get(ORDERS + "/ord_001", null), 401, "UNAUTHENTICATED");

        // 403 staff token calling buyer endpoint
        String staffId = UUID.randomUUID().toString();
        new AccountRows(jdbc).create(staffId, "STAFF", "ACTIVE", "OPS_ADMIN");
        String staffToken = TestTokens.staff(staffId, "OPS_ADMIN");
        assertProblem(get(ORDERS, staffToken), 403, "FORBIDDEN");
        assertProblem(get(ORDERS + "/ord_001", staffToken), 403, "FORBIDDEN");

        // 403 suspended buyer
        String suspendedId = UUID.randomUUID().toString();
        new AccountRows(jdbc).create(suspendedId, "BUYER", "SUSPENDED", "BUYER");
        String suspendedToken = TestTokens.buyer(suspendedId, "BUYER");
        assertProblem(get(ORDERS, suspendedToken), 403, "ACCOUNT_NOT_ACTIVE");
        assertProblem(get(ORDERS + "/ord_001", suspendedToken), 403, "ACCOUNT_NOT_ACTIVE");
    }

    @Test
    void listsAndGetsBuyerOrdersWithNoStoreAndZeroPiiInLogs() {
        Buyer buyerA = activeBuyer();
        Buyer buyerB = activeBuyer();

        String sentinelName = "機密收件人XYZ";
        String sentinelPhone = "0987654321";
        String sentinelAddress = "台北市測試區絕密路999號";

        Instant t1 = Instant.parse("2027-01-02T05:00:00Z");
        SeededOrder order1 = seedOrder(buyerA.id(), t1, "PENDING_PAYMENT", sentinelName, sentinelPhone, sentinelAddress, false);
        SeededOrder order2 = seedOrder(buyerA.id(), t1.plusSeconds(30), "CANCELLING", sentinelName, sentinelPhone, sentinelAddress, true);
        SeededOrder order3 = seedOrder(buyerA.id(), t1.plusSeconds(60), "SHIPPED", sentinelName, sentinelPhone, sentinelAddress, false);

        Logger orderingLogger = (Logger) LoggerFactory.getLogger("io.github.joe830507.mercato.ordering");
        ListAppender<ILoggingEvent> logAppender = new ListAppender<>();
        logAppender.start();
        orderingLogger.addAppender(logAppender);

        try {
            // Page 1 (size=2)
            HttpResponse<String> listResp1 = get(ORDERS + "?size=2", buyerA.token());
            assertThat(listResp1.statusCode()).isEqualTo(200);
            assertThat(listResp1.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
            assertThat(listResp1.headers().firstValue("X-Correlation-Id").orElse("")).isNotBlank();
            JsonNode page1 = json.readTree(listResp1.body());
            assertThat(page1.get("hasMore").asBoolean()).isTrue();
            assertThat(page1.get("items").size()).isEqualTo(2);
            assertThat(page1.get("items").get(0).get("orderId").asString()).isEqualTo(order3.orderId());
            assertThat(page1.get("items").get(0).has("recipient")).isFalse();
            assertThat(page1.get("items").get(1).get("orderId").asString()).isEqualTo(order2.orderId());

            String nextCursor = page1.get("nextCursor").asString();

            // Page 2 with cursor
            HttpResponse<String> listResp2 = get(
                    ORDERS + "?size=2&cursor=" + URLEncoder.encode(nextCursor, StandardCharsets.UTF_8), buyerA.token());
            assertThat(listResp2.statusCode()).isEqualTo(200);
            JsonNode page2 = json.readTree(listResp2.body());
            assertThat(page2.get("hasMore").asBoolean()).isFalse();
            assertThat(page2.get("nextCursor").isNull()).isTrue();
            assertThat(page2.get("items").size()).isEqualTo(1);
            assertThat(page2.get("items").get(0).get("orderId").asString()).isEqualTo(order1.orderId());

            // Cross-buyer cursor reuse rejected with 400 INVALID_CURSOR
            JsonNode crossCursorProblem = assertProblem(
                    get(ORDERS + "?size=2&cursor=" + URLEncoder.encode(nextCursor, StandardCharsets.UTF_8), buyerB.token()),
                    400, "INVALID_REQUEST");
            assertThat(crossCursorProblem.at("/details/errors/0/field").asString()).isEqualTo("cursor");
            assertThat(crossCursorProblem.at("/details/errors/0/code").asString()).isEqualTo("INVALID_CURSOR");

            // Detail of staff-cancelled order: checkoutId, paymentDeadlineAt, totalAmountMinor, recipient, PLATFORM cancellation
            HttpResponse<String> detailResp = get(ORDERS + "/" + order2.orderId(), buyerA.token());
            assertThat(detailResp.statusCode()).isEqualTo(200);
            assertThat(detailResp.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
            JsonNode detail = json.readTree(detailResp.body());
            assertThat(detail.get("checkoutId").asString()).isEqualTo(order2.checkoutId());
            assertThat(detail.get("paymentDeadlineAt").asString()).isNotBlank();
            assertThat(detail.get("totalAmountMinor").asLong()).isEqualTo(128000L);
            assertThat(detail.at("/recipient/name").asString()).isEqualTo(sentinelName);
            assertThat(detail.at("/recipient/phone").asString()).isEqualTo(sentinelPhone);
            assertThat(detail.at("/recipient/address").asString()).isEqualTo(sentinelAddress);
            assertThat(detail.at("/cancellation/cancelledBy").asString()).isEqualTo("PLATFORM");
            assertThat(detail.at("/cancellation/reason").isNull()).isTrue();
            assertThat(detailResp.body()).doesNotContain("Secret internal staff reason").doesNotContain("staff_secret_01");

            // History entries contain ONLY status and occurredAt
            for (JsonNode entry : detail.get("history")) {
                assertThat(entry.propertyNames()).containsExactlyInAnyOrder("status", "occurredAt");
            }

            // Cross-account isolation: Buyer B gets 404 for Buyer A's orderId and empty list for Buyer A's orderNo
            assertProblem(get(ORDERS + "/" + order1.orderId(), buyerB.token()), 404, "NOT_FOUND");
            HttpResponse<String> crossOrderNo = get(ORDERS + "?orderNo=" + order1.orderNo(), buyerB.token());
            assertThat(crossOrderNo.statusCode()).isEqualTo(200);
            assertThat(json.readTree(crossOrderNo.body()).get("items").size()).isZero();

            String admin = staff();
            ok(get(ADMIN + "?orderNo=" + order1.orderNo(), admin));
            ok(get(ADMIN + "/" + order1.orderId(), admin));

            // Zero recipient PII in ordering logs
            List<String> loggedMessages = logAppender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .toList();
            assertThat(loggedMessages).noneSatisfy(msg -> assertThat(msg)
                    .containsAnyOf(sentinelName, sentinelPhone, sentinelAddress));
        } finally {
            orderingLogger.detachAppender(logAppender);
            logAppender.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ord.bad", "ord%20bad", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    void rejectsInvalidOrderIdPathParameterWith400WithoutEchoingInput(String badOrderId) {
        Buyer buyer = activeBuyer();
        HttpResponse<String> resp = get(ORDERS + "/" + badOrderId, buyer.token());
        JsonNode problem = assertProblem(resp, 400, "INVALID_REQUEST");
        assertThat(problem.at("/details/errors/0/field").asString()).isEqualTo("orderId");
        assertThat(problem.at("/details/errors/0/code").asString()).isEqualTo("INVALID_FORMAT");
        assertThat(problem.at("/details/errors/0/reason").asString()).doesNotContain(badOrderId);
    }

    @Test
    void validatesQueryParametersWithStructuredFieldErrors() {
        Buyer buyer = activeBuyer();

        JsonNode badSize0 = assertProblem(get(ORDERS + "?size=0", buyer.token()), 400, "INVALID_REQUEST");
        assertThat(badSize0.at("/details/errors/0/field").asString()).isEqualTo("size");
        assertThat(badSize0.at("/details/errors/0/code").asString()).isEqualTo("INVALID_VALUE");

        JsonNode badSize101 = assertProblem(get(ORDERS + "?size=101", buyer.token()), 400, "INVALID_REQUEST");
        assertThat(badSize101.at("/details/errors/0/field").asString()).isEqualTo("size");
        assertThat(badSize101.at("/details/errors/0/code").asString()).isEqualTo("INVALID_VALUE");

        JsonNode badSizeAlpha = assertProblem(get(ORDERS + "?size=abc", buyer.token()), 400, "INVALID_REQUEST");
        assertThat(badSizeAlpha.at("/details/errors/0/field").asString()).isEqualTo("size");
        assertThat(badSizeAlpha.at("/details/errors/0/code").asString()).isEqualTo("INVALID_VALUE");
        assertThat(badSizeAlpha.at("/details/errors/0/reason").asString()).doesNotContain("abc");

        JsonNode badStatus = assertProblem(get(ORDERS + "?status=BOGUS", buyer.token()), 400, "INVALID_REQUEST");
        assertThat(badStatus.at("/details/errors/0/field").asString()).isEqualTo("status");
        assertThat(badStatus.at("/details/errors/0/code").asString()).isEqualTo("INVALID_VALUE");
        assertThat(badStatus.at("/details/errors/0/reason").asString()).doesNotContain("BOGUS");

        String longOrderNo = "X".repeat(65);
        JsonNode badOrderNo = assertProblem(get(ORDERS + "?orderNo=" + longOrderNo, buyer.token()), 400, "INVALID_REQUEST");
        assertThat(badOrderNo.at("/details/errors/0/field").asString()).isEqualTo("orderNo");
        assertThat(badOrderNo.at("/details/errors/0/code").asString()).isEqualTo("INVALID_FORMAT");
        assertThat(badOrderNo.at("/details/errors/0/reason").asString()).doesNotContain(longOrderNo);

        JsonNode badCursor = assertProblem(get(ORDERS + "?cursor=tampered-val", buyer.token()), 400, "INVALID_REQUEST");
        assertThat(badCursor.at("/details/errors/0/field").asString()).isEqualTo("cursor");
        assertThat(badCursor.at("/details/errors/0/code").asString()).isEqualTo("INVALID_CURSOR");
        assertThat(badCursor.at("/details/errors/0/reason").asString()).doesNotContain("tampered-val");
    }

    @ParameterizedTest
    @ValueSource(strings = {ORDERS, ADMIN, ADMIN + "/ord_timeout"})
    void returns503WithNoStoreAndNoSqlLeakWhenQueryExceedsStatementTimeout(String path) throws Exception {
        String token = path.startsWith(ADMIN) ? staff() : activeBuyer().token();
        try (Connection lockConn = dataSource.getConnection()) {
            lockConn.setAutoCommit(false);
            try (Statement stmt = lockConn.createStatement()) {
                stmt.execute("LOCK TABLE mercato_ordering.orders IN ACCESS EXCLUSIVE MODE");

                Instant start = Instant.now();
                HttpResponse<String> response = loggedFailure(() -> get(path, token), "QUERY_TIMEOUT", "57014");
                Duration elapsed = Duration.between(start, Instant.now());

                assertProblem(response, 503, "SERVICE_UNAVAILABLE");
                assertThat(elapsed).isBetween(Duration.ofSeconds(4), Duration.ofSeconds(9));
                assertThat(response.body())
                        .doesNotContainIgnoringCase("SELECT")
                        .doesNotContainIgnoringCase("mercato_ordering")
                        .doesNotContainIgnoringCase("statement timeout")
                        .doesNotContainIgnoringCase("canceling statement");
            } finally {
                lockConn.rollback();
            }
        }
    }

    private static final String ADMIN = "/api/v1/admin/orders";

    private String staff() {
        String id = UUID.randomUUID().toString();
        new AccountRows(jdbc).create(id, "STAFF", "ACTIVE", "OPS_ADMIN");
        return TestTokens.staff(id, "OPS_ADMIN");
    }

    private HttpResponse<String> post(String path, String token, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
        return json.readTree(response.body());
    }

    @Test
    void adminReadsMaskedPagesAndFullCancellationWithHalfOpenBounds() {
        String token = staff();
        var buyer = activeBuyer();
        var start = Instant.parse("2025-05-01T01:00:00.123456Z");
        var order = seedOrder(buyer.id(), start, "CANCELLING", "王小明", "0912345678", "私人地址", true);
        seedOrder(buyer.id(), start.plusSeconds(1), "PAID", "John Smith", "0912345678", "私人地址", false);
        var filter = ADMIN + "?createdFrom=" + start + "&createdTo=" + start.plusSeconds(1);
        var list = ok(get(filter, token));
        assertThat(list.get("items").size()).isOne();
        assertThat(list.toString()).contains("王○明", "0912-***-678", buyer.id(), order.orderNo())
                .doesNotContain("address", "私人地址", "王小明", "0912345678");
        assertThat(ok(get(filter + "&status=PAID", token)).get("items").size()).isZero();
        assertThat(ok(get(ADMIN + "?orderNo=" + order.orderNo(), token)).get("items").size()).isOne();
        var page = ADMIN + "?size=1&createdFrom=" + start + "&createdTo=" + start.plusSeconds(2);
        var cursor = ok(get(page, token)).get("nextCursor").asString();
        assertThat(ok(get(page + "&cursor=" + cursor, token)).toString()).contains(order.orderNo());
        assertProblem(get(filter + "&cursor=" + cursor, token), 400, "INVALID_REQUEST");
        assertProblem(get(ADMIN + "?createdFrom=" + start + "&createdTo=" + start.minusSeconds(1), token),
                400, "INVALID_REQUEST");
        assertProblem(get(ADMIN + "?createdTo=invalid", token), 400, "INVALID_REQUEST");
        var detail = ok(get(ADMIN + "/" + order.orderId(), token));
        assertThat(detail.toString()).contains("王小明", "0912345678", "私人地址", buyer.id());
        assertThat(detail.at("/history/2/actorId").asString()).isEqualTo("staff_secret_01");
        assertThat(detail.at("/cancellation/reason").asString()).isEqualTo("Secret internal staff reason");
        assertProblem(get(ADMIN, buyer.token()), 403, "FORBIDDEN");
        assertProblem(get(ADMIN, null), 401, "UNAUTHENTICATED");
        assertProblem(get(ADMIN + "/ord.bad", token), 400, "INVALID_REQUEST");
    }

    @Test
    void fulfillsAndConfirmsExactlyOnceWithAuditAndOwnership() throws Exception {
        String token = staff();
        var buyer = activeBuyer();
        var order = seedOrder(buyer.id(), Instant.parse("2025-02-01T01:00:00Z"), "PAID",
                "秘密名字", "0912345678", "秘密地址", false);
        String path = ADMIN + "/" + order.orderId();
        String confirm = ORDERS + "/" + order.orderId() + "/confirm-receipt";
        assertProblem(post(path + "/accept", buyer.token(), ""), 403, "FORBIDDEN");
        assertProblem(post(confirm, token, ""), 403, "FORBIDDEN");
        assertProblem(post(confirm, buyer.token(), ""), 409, "INVALID_STATUS_TRANSITION");
        assertProblem(post(ADMIN + "/missing/accept", token, ""), 404, "NOT_FOUND");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM mercato_iam.audit_logs WHERE resource_id = 'missing'
                AND action = 'ORDER_ACCEPT' AND outcome = 'DENIED' AND metadata->>'code' = 'NOT_FOUND'
                """, Integer.class)).isOne();
        for (int i = 0; i < 2; i++) {
            assertThat(ok(post(path + "/accept", token, "")).get("status").asString()).isEqualTo("PREPARING");
        }
        String shipment = """
                {"carrier":" TCAT ","trackingNumber":" TRK-01 "}
                """;
        for (String bad : List.of("{", "{}", shipment.replace("TCAT", " "), shipment.replace("TCAT", "a".repeat(51)),
                shipment.replace("TRK-01", "a".repeat(51)), shipment.replace("TRK-01", "A B"),
                shipment.replace("TRK-01", "A*"), shipment.replace("TCAT", "A\\nB"))) {
            assertProblem(post(path + "/ship", token, bad), 400, "INVALID_REQUEST");
        }
        for (int i = 0; i < 2; i++) {
            var state = ok(post(path + "/ship", token, shipment));
            assertThat(state.get("status").asString()).isEqualTo("SHIPPED");
            assertThat(state.toString()).doesNotContain("recipient", "秘密名字", "0912345678", "秘密地址");
        }
        var conflict = assertProblem(post(path + "/ship", token, shipment.replace("TCAT", "OTHER")),
                409, "INVALID_STATUS_TRANSITION");
        assertThat(conflict.at("/details/action").asString()).isEqualTo("SHIP");
        assertThat(conflict.at("/details/currentStatus").asString()).isEqualTo("SHIPPED");
        assertProblem(post(path + "/ship", token, shipment.replace("01", "02")), 409, "INVALID_STATUS_TRANSITION");
        for (int i = 0; i < 2; i++) {
            assertThat(ok(post(path + "/deliver", token, "")).get("status").asString()).isEqualTo("DELIVERED");
        }
        assertProblem(post(confirm, activeBuyer().token(), "{}"), 404, "NOT_FOUND");
        for (int i = 0; i < 2; i++) {
            assertThat(ok(post(confirm, buyer.token(), "")).get("status").asString()).isEqualTo("COMPLETED");
        }
        var detail = ok(get(path, token));
        assertThat(detail.get("history").size()).isEqualTo(6);
        assertThat(detail.at("/history/5/actorId").asString()).isEqualTo(buyer.id());
        assertThat(detail.at("/shipment/trackingNumber").asString()).isEqualTo("TRK-01");
        var audit = jdbc.queryForList("""
                SELECT row_to_json(a)::text FROM mercato_iam.audit_logs a
                WHERE resource_id = ? AND action LIKE 'ORDER_%'
                """, String.class, order.orderId());
        assertThat(audit).hasSize(5);
        assertThat(audit.toString()).contains("ORDER_ACCEPT", "ORDER_SHIP", "ORDER_DELIVER", "DENIED",
                "INVALID_STATUS_TRANSITION", order.orderNo(), "TRK-01").doesNotContain("秘密名字", "0912345678", "秘密地址");
    }

    @Test
    void adminDetailKeepsSnapshotAcrossConcurrentAccept() throws Exception {
        var token = staff();
        var order = seedOrder(activeBuyer().id(), Instant.parse("2025-02-01T01:00:00Z"), "PAID",
                "Test", "0912345678", "Address", false);
        var path = ADMIN + "/" + order.orderId();
        try (Connection lock = dataSource.getConnection(); Statement stmt = lock.createStatement()) {
            lock.setAutoCommit(false);
            stmt.execute("LOCK TABLE mercato_ordering.order_items IN ACCESS EXCLUSIVE MODE");
            var read = java.util.concurrent.CompletableFuture.supplyAsync(() -> get(path, token));
            try {
                org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(3)).until(() ->
                        jdbc.queryForObject("""
                                SELECT EXISTS (SELECT 1 FROM pg_locks
                                WHERE relation = 'mercato_ordering.order_items'::regclass AND NOT granted)
                                """, Boolean.class));
                ok(post(path + "/accept", token, ""));
            } finally {
                lock.rollback();
            }
            var snapshot = ok(read.get(5, java.util.concurrent.TimeUnit.SECONDS));
            assertThat(snapshot.get("status").asString()).isEqualTo("PAID");
            assertThat(snapshot.get("history").size()).isEqualTo(2);
            assertThat(ok(get(path, token)).at("/history/2/toStatus").asString()).isEqualTo("PREPARING");
        }
    }

    private String singlePermission(String realm, String role, String permission) {
        var timestamp = Timestamp.from(Instant.parse("2025-01-01T00:00:00Z"));
        jdbc.update("""
                INSERT INTO mercato_iam.roles (role_id, role_code, realm_type, scope_type, display_name, is_system,
                    allows_reserved, version, created_at, updated_at)
                VALUES (gen_random_uuid(), ?, ?, 'PLATFORM', 'Ordering', false, false, 1, ?, ?)
                """, role, realm, timestamp, timestamp);
        jdbc.update("""
                INSERT INTO mercato_iam.role_permissions (role_id, permission_code, allows_reserved, is_reserved, created_at)
                SELECT role_id, ?, false, false, ? FROM mercato_iam.roles WHERE role_code=?
                """, permission, timestamp, role);
        String id = UUID.randomUUID().toString();
        new AccountRows(jdbc).create(id, realm, "ACTIVE", role);
        return realm.equals("STAFF") ? TestTokens.staff(id) : TestTokens.buyer(id);
    }

    @Test
    void checksReadShipAndConfirmPermissionsIndependently() throws Exception {
        var reader = singlePermission("STAFF", "ORDER_READER", "order:read");
        var shipper = singlePermission("STAFF", "ORDER_SHIPPER", "order:ship");
        var buyer = singlePermission("BUYER", "BUYER_READER", "order:own:read");
        ok(get(ADMIN, reader));
        assertProblem(get(ADMIN, shipper), 403, "FORBIDDEN");
        assertProblem(get(ADMIN + "/missing", shipper), 403, "FORBIDDEN");
        for (String action : List.of("accept", "ship", "deliver")) {
            String path = ADMIN + "/missing_permission/" + action;
            String body = """
                    {"carrier":"test","trackingNumber":"OK"}
                    """;
            assertProblem(post(path, reader, body), 403, "FORBIDDEN");
            assertProblem(post(path, shipper, body), 404, "NOT_FOUND");
        }
        assertProblem(post(ORDERS + "/missing/confirm-receipt", buyer, ""), 403, "FORBIDDEN");
    }

    private HttpResponse<String> loggedFailure(java.util.concurrent.Callable<HttpResponse<String>> request,
                                               String reason, String sqlState) throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger("io.github.joe830507.mercato.ordering");
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            var response = request.call();
            String id = response.headers().firstValue("X-Correlation-Id").orElseThrow();
            assertThat(events.list).anySatisfy(event -> {
                assertThat(event.getFormattedMessage()).contains("correlation_id=" + id, "reason=" + reason,
                        "cause=", "sql_state=" + sqlState);
                if (response.statusCode() == 500) {
                    assertThat(event.getFormattedMessage()).contains("UNKNOWN_COMMIT");
                }
            });
            assertThat(events.list).allSatisfy(event -> {
                assertThat(event.getThrowableProxy()).isNull();
                assertThat(event.getFormattedMessage()).doesNotContain("秘密名字", "0912345678", "秘密地址",
                        "mercato_ordering", "statement timeout", "lock timeout").doesNotContainIgnoringCase("select ");
            });
            return response;
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    @ParameterizedTest
    @CsvSource({"ACCEPT,true", "ACCEPT,false", "CONFIRM_RECEIPT,true", "CONFIRM_RECEIPT,false"})
    void disconnectAtTransitionCommitIsUnknownAndRetryIsSafe(String trigger, boolean committed) throws Exception {
        var buyer = activeBuyer();
        String admin = staff();
        boolean accept = trigger.equals("ACCEPT");
        var order = seedOrder(buyer.id(), Instant.parse("2025-01-01T00:00:00Z"), accept ? "PAID" : "SHIPPED",
                "秘密名字", "0912345678", "秘密地址", false);
        String id = order.orderId();
        if (!accept) {
            ok(post(ADMIN + "/" + id + "/deliver", admin, ""));
        }
        String path = accept ? ADMIN + "/" + id + "/accept" : ORDERS + "/" + id + "/confirm-receipt";
        String token = accept ? admin : buyer.token();
        String expected = accept ? "PREPARING" : "COMPLETED";
        transactions.fault = new Disconnect(id, trigger, committed);
        try {
            var response = loggedFailure(() -> post(path, token, ""), "CONNECTION_FAILURE", "08006");
            assertProblem(response, 500, "INTERNAL_ERROR");
            assertThat(response.body()).doesNotContain("SELECT", "秘密名字", "0912345678", "秘密地址");
            assertThat(transactions.fault).isNull();
        } finally {
            transactions.fault = null;
        }
        assertThat(jdbc.queryForObject("SELECT status FROM mercato_ordering.orders WHERE order_id=?", String.class, id))
                .isEqualTo(committed ? expected : (accept ? "PAID" : "DELIVERED"));
        assertThat(ok(post(path, token, "")).get("status").asString()).isEqualTo(expected);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM mercato_ordering.order_status_history WHERE order_id=? AND trigger_code=?
                """, Integer.class, id, trigger)).isOne();
        assertThat(jdbc.queryForList("""
                SELECT action FROM mercato_iam.audit_logs WHERE resource_id=? AND outcome='SUCCESS'
                """, String.class, id)).containsExactly(accept ? "ORDER_ACCEPT" : "ORDER_DELIVER");
    }

    @Test
    void preCommitLockTimeoutRemainsRetryable() throws Exception {
        var order = seedOrder(activeBuyer().id(), Instant.parse("2025-01-01T00:00:00Z"), "PAID",
                "秘密名字", "0912345678", "秘密地址", false);
        String token = staff();
        String path = ADMIN + "/" + order.orderId() + "/accept";
        try (Connection lock = dataSource.getConnection();
             var query = lock.prepareStatement("SELECT 1 FROM mercato_ordering.orders WHERE order_id=? FOR UPDATE")) {
            lock.setAutoCommit(false);
            try {
                query.setString(1, order.orderId());
                query.executeQuery();
                assertProblem(loggedFailure(() -> post(path, token, ""), "LOCK_TIMEOUT", "55P03"),
                        503, "SERVICE_UNAVAILABLE");
            } finally {
                lock.rollback();
            }
        }
        ok(post(path, token, ""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"createdFrom", "createdTo"})
    void validatesFilterYears(String field) {
        String path = ADMIN + "?" + field + "=";
        String token = staff();
        for (String year : List.of("0001", "9999")) {
            ok(get(path + year + "-01-01T00:00:00Z", token));
        }
        for (String year : List.of("-5000", "0000", "%2B10000", "10000")) {
            var body = assertProblem(get(path + year + "-01-01T00:00:00Z", token), 400, "INVALID_REQUEST");
            assertThat(body.at("/details/errors/0/field").asString()).isEqualTo(field);
            assertThat(body.at("/details/errors/0/code").asString()).isEqualTo("INVALID_FORMAT");
        }
    }
}
