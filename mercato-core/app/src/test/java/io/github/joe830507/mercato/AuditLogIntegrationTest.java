package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogRecord;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.internal.audit.AuditClientInfoPurgeJob;
import io.github.joe830507.mercato.iam.internal.audit.DefaultAuditLogWriter;
import io.github.joe830507.mercato.iam.internal.security.IamSecurityConfiguration;
import io.github.joe830507.mercato.iam.internal.security.MercatoJwtDecoderRegistry;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "mercato.outbox.relay-scheduling-enabled=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.logging.export.otlp.enabled=false",
                "mercato.security.buyer.issuer-uri=" + AuditLogIntegrationTest.BUYER_REALM,
                "mercato.security.staff.issuer-uri=" + AuditLogIntegrationTest.STAFF_REALM
        }
)
class AuditLogIntegrationTest {

    static final String BUYER_REALM = "https://auth.mercato.test/realms/mercato-buyer";
    static final String STAFF_REALM = "https://auth.mercato.test/realms/mercato-staff";

    private static final String AUDIT_LOGS = "/api/v1/admin/audit-logs";
    private static final KeyPair KEY_PAIR = generateRsaKeyPair();

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestDecoderConfiguration {

        @Bean
        @Primary
        MercatoJwtDecoderRegistry testJwtDecoderRegistry(Clock clock) {
            Map<String, JwtDecoder> decoders = Map.of(
                    BUYER_REALM, decoder(BUYER_REALM, "mercato-buyer", clock),
                    STAFF_REALM, decoder(STAFF_REALM, "mercato-staff", clock)
            );
            return issuer -> Optional.ofNullable(decoders.get(issuer));
        }

        private static JwtDecoder decoder(String issuer, String audience, Clock clock) {
            NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey((RSAPublicKey) KEY_PAIR.getPublic()).build();
            decoder.setJwtValidator(IamSecurityConfiguration.buildTokenValidator(issuer, audience, clock));
            return decoder;
        }
    }

    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final String resourceId = UUID.randomUUID().toString();

    @LocalServerPort
    private int port;

    @Autowired
    private AuditLogWriter auditLogWriter;

    @Autowired
    private AuditClientInfoPurgeJob purgeJob;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private Clock clock;

    @Test
    void returnsJsonObjectsAndSourceFieldsButNoClientInfo() throws Exception {
        Instant occurredAt = Instant.parse("2026-01-02T03:04:05.123456Z");
        auditLogWriter.recordFailed(entry()
                .keycloakEvent("kc_" + UUID.randomUUID(), occurredAt)
                .metadata(Map.of("error", "invalid_user_credentials", "actorVerified", false))
                .ipAddress("192.0.2.7")
                .build());
        auditLogWriter.recordDenied(entry()
                .beforeState(Map.of("status", "FAILED"))
                .afterState(Map.of("status", "PENDING"))
                .userAgent("secret-agent/1.0")
                .build());

        HttpResponse<String> response = listAsAdmin("resourceId=" + resourceId);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).doesNotContain("192.0.2.7", "secret-agent", "ipAddress", "userAgent", "Json\"");
        JsonNode page = objectMapper.readTree(response.body());
        assertThat(page.propertyNames()).containsExactlyInAnyOrder("items", "nextCursor", "hasMore");
        assertThat(page.get("nextCursor").isNull()).isTrue();
        assertThat(page.get("hasMore").booleanValue()).isFalse();
        JsonNode mercato = page.get("items").get(0);
        assertThat(mercato.propertyNames()).containsExactlyInAnyOrder(
                "auditId", "actorId", "actorRole", "actorRealm", "action", "resourceType", "resourceId", "outcome",
                "beforeState", "afterState", "reason", "metadata", "correlationId", "traceId", "source",
                "occurredAt", "createdAt");
        assertThat(mercato.get("source").asString()).isEqualTo("MERCATO");
        assertThat(mercato.get("occurredAt").isNull()).isTrue();
        assertThat(mercato.get("beforeState").get("status").asString()).isEqualTo("FAILED");
        assertThat(mercato.get("afterState").get("status").asString()).isEqualTo("PENDING");
        assertThat(mercato.get("metadata").isNull()).isTrue();
        JsonNode keycloak = page.get("items").get(1);
        assertThat(keycloak.get("source").asString()).isEqualTo("KEYCLOAK");
        assertThat(keycloak.get("outcome").asString()).isEqualTo("FAILED");
        assertThat(keycloak.get("occurredAt").asString()).isEqualTo(occurredAt.toString());
        assertThat(keycloak.get("beforeState").isNull()).isTrue();
        assertThat(keycloak.get("metadata").get("actorVerified").booleanValue()).isFalse();
    }

    @Test
    void followsCursorsToTheLastPage() throws Exception {
        List<String> newestFirst = new ArrayList<>();
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        for (int i = 0; i < 4; i++) {
            // One microsecond apart, so a cursor cut to milliseconds would skip rows.
            newestFirst.addFirst(recordKeycloakEvent(base.plusNanos(i * 1000L)));
        }

        List<String> paged = new ArrayList<>();
        String cursor = "";
        for (int pageNumber = 1; pageNumber <= 2; pageNumber++) {
            JsonNode page = objectMapper.readTree(
                    listAsAdmin("size=2&resourceId=" + resourceId + "&cursor=" + cursor).body());
            page.get("items").forEach(item -> paged.add(item.get("auditId").asString()));
            assertThat(page.get("hasMore").booleanValue()).isEqualTo(pageNumber == 1);
            cursor = page.get("nextCursor").asString();
        }

        assertThat(paged).containsExactlyElementsOf(newestFirst);
    }

    @Test
    void filtersByEventTimeAndOutcome() throws Exception {
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        String first = recordKeycloakEvent(base);
        recordKeycloakEvent(base.plusSeconds(60));

        String range = "&from=" + base + "&to=" + base.plusSeconds(60);
        String sameRangeWithOffset = "&from=" + encode("2026-01-01T08:00:00+08:00") + "&to=2026-01-01T00:01:00Z";
        for (String query : List.of(range, sameRangeWithOffset, range + "&outcome=FAILED")) {
            JsonNode items = objectMapper.readTree(listAsAdmin("resourceId=" + resourceId + query).body()).get("items");
            assertThat(items).as(query).hasSize(1);
            assertThat(items.get(0).get("auditId").asString()).isEqualTo(first);
        }
        assertThat(objectMapper.readTree(
                listAsAdmin("resourceId=" + resourceId + range + "&outcome=SUCCESS").body()).get("items")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "size=0", "size=101", "outcome=UNKNOWN", "actorId=%00", "from=yesterday",
            "from=-1000000000-01-01T00:00:00Z", "to=%2B1000000000-12-31T23:59:59Z", "cursor=***", "cursor=c2VxOjE"
    })
    void rejectsInvalidParameters(String query) throws Exception {
        assertInvalidRequest(query);
    }

    @Test
    void rejectsOversizedFiltersAndForgedCursors() throws Exception {
        assertInvalidRequest("actorId=" + "a".repeat(129));
        assertInvalidRequest("resourceId=" + "a".repeat(129));
        assertInvalidRequest("resourceType=" + "a".repeat(65));
        for (String cursor : List.of("at:", "at:2026-01-01T00:00:00Z", "at:2026-01-01T00:00:00Z|x", "at:x|" + UUID.randomUUID(),
                "at:+1000000000-12-31T23:59:59Z|" + UUID.randomUUID())) {
            assertInvalidRequest("cursor=" + Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(cursor.getBytes(StandardCharsets.UTF_8)));
        }
    }

    @Test
    void storesClientInfoOfRejectedRequestsFor180Days() throws Exception {
        String filterChainDenial = "corr-" + UUID.randomUUID();
        String controllerDenial = "corr-" + UUID.randomUUID();
        String replay = "/api/v1/admin/outbox/" + UUID.randomUUID() + "/replay";

        assertThat(send("GET", AUDIT_LOGS, token(BUYER_REALM, "mercato-buyer", "BUYER"), filterChainDenial)
                .statusCode()).isEqualTo(403);
        assertThat(send("POST", replay, token(STAFF_REALM, "mercato-staff", "ADMIN"), controllerDenial)
                .statusCode()).isEqualTo(404);

        for (String correlationId : List.of(filterChainDenial, controllerDenial)) {
            Map<String, Object> clientInfo = clientInfo(correlationId);
            assertThat(clientInfo.get("ip_address")).isIn("127.0.0.1", "0:0:0:0:0:0:0:1");
            assertThat(clientInfo.get("user_agent")).isEqualTo("audit-test/1.0");
            assertThat(clientInfo.get("retention")).isEqualTo(Duration.ofDays(180).toSeconds());
        }
    }

    @Test
    void rejectedRequestsLeaveNoTokenFromThePath() throws Exception {
        String admin = token(STAFF_REALM, "mercato-staff", "ADMIN");
        String buyer = token(BUYER_REALM, "mercato-buyer", "BUYER");
        // The padding puts the 128-character limit of resource_id inside the token's first and second part.
        for (String padding : List.of("x", "x".repeat(80), "x".repeat(100))) {
            String path = "/api/v1/admin/" + padding + "/" + admin + "/tail";
            assertNoTokenStored(path, buyer, 403, admin);
            assertNoTokenStored(path, admin, 404, admin);
        }
    }

    private void assertNoTokenStored(String path, String caller, int status, String tokenInPath) throws Exception {
        double before = meterRegistry.counter(DefaultAuditLogWriter.SENSITIVE_FIELD_BLOCKED_METRIC).count();
        String correlationId = "corr-" + UUID.randomUUID();

        assertThat(send("GET", path, caller, correlationId).statusCode()).isEqualTo(status);

        Map<String, Object> stored = jdbcTemplate.queryForMap("""
                SELECT resource_id, metadata ->> 'path' AS path FROM mercato_iam.audit_logs WHERE correlation_id = ?
                """, correlationId);
        assertThat(stored.values()).allSatisfy(value -> assertThat((String) value)
                .startsWith(value == stored.get("path") ? "/api/v1/admin/" : "GET /api/v1/admin/")
                .contains("/[RED")
                .doesNotContain("eyJ", tokenInPath.split("\\.")[1].substring(0, 8), tokenInPath.split("\\.")[2]));
        assertThat((String) stored.get("path")).endsWith("/[REDACTED]/tail");
        assertThat(meterRegistry.counter(DefaultAuditLogWriter.SENSITIVE_FIELD_BLOCKED_METRIC).count())
                .isEqualTo(before + 2);
    }

    @Test
    void cleansClientInfo() {
        String zoned = "corr-" + UUID.randomUUID();
        auditLogWriter.recordDenied(entry().correlationId(zoned)
                .ipAddress("fe80::1%eth0").userAgent("line1\r\nline2\u0000" + "x".repeat(600)).build());
        String invalid = "corr-" + UUID.randomUUID();
        auditLogWriter.recordDenied(entry().correlationId(invalid)
                .ipAddress("1".repeat(46)).userAgent("agent").build());

        assertThat(clientInfo(zoned).get("ip_address")).isEqualTo("fe80::1");
        assertThat((String) clientInfo(zoned).get("user_agent")).startsWith("line1line2x").hasSize(512);
        assertThat(clientInfo(invalid).get("ip_address")).isNull();
    }

    @Test
    void keycloakEventsNeverTakeClientInfoFromTheCurrentRequest() {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        try {
            recordKeycloakEvent(Instant.parse("2026-01-01T00:00:00Z"));
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }

        assertThat(countClientInfo()).isZero();
    }

    @Test
    void dropsSensitiveFieldsRaisesAnAlertAndStillWritesTheAuditLog() {
        Logger logger = (Logger) LoggerFactory.getLogger(DefaultAuditLogWriter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        double before = meterRegistry.counter(DefaultAuditLogWriter.SENSITIVE_FIELD_BLOCKED_METRIC).count();
        AuditLogRecord written;
        try {
            written = auditLogWriter.recordDenied(entry()
                    .beforeState(Map.of("status", "ACTIVE", "password", "leaked-value"))
                    .metadata(Map.of("request", Map.of("accessToken", "leaked-value", "method", "POST")))
                    .build());
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(jdbcTemplate.queryForObject(
                "SELECT before_state::text || metadata::text FROM mercato_iam.audit_logs WHERE audit_id = ?",
                String.class, written.auditId()))
                .isEqualTo("{\"status\": \"ACTIVE\"}{\"request\": {\"method\": \"POST\"}}");
        assertThat(meterRegistry.counter(DefaultAuditLogWriter.SENSITIVE_FIELD_BLOCKED_METRIC).count())
                .isEqualTo(before + 2);
        assertThat(appender.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getFormattedMessage())
                    .contains("AUDIT_SENSITIVE_FIELD_BLOCKED", "password", "accessToken")
                    .doesNotContain("leaked-value");
        });
    }

    /** Catalog states have their own allowlists; a product without a brand stores it as null. */
    @Test
    void storesTheStateFieldsOfACatalogResource() {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("title", "Headphones");
        state.put("brand", null);
        state.put("skuCount", 2);
        state.put("description", "dropped");

        AuditLogRecord written = auditLogWriter.recordDenied(
                entry().resourceType("product").beforeState(state).afterState(state).build());

        String stored = "{\"brand\": null, \"title\": \"Headphones\", \"skuCount\": 2}";
        assertThat(jdbcTemplate.queryForObject(
                "SELECT before_state::text || after_state::text FROM mercato_iam.audit_logs WHERE audit_id = ?",
                String.class, written.auditId()))
                .isEqualTo(stored + stored);
    }

    @Test
    void storesOnlyStockQuantitiesBeforeAndAfterAdjustment() {
        AuditLogRecord written = new TransactionTemplate(transactionManager).execute(status ->
                auditLogWriter.recordSuccess(entry().action("STOCK_ADJUST").resourceType("stock")
                        .beforeState(Map.of("availableQty", 2, "reservedQty", 3, "version", 1))
                        .afterState(Map.of("availableQty", 0, "reservedQty", 3, "delta", -2))
                        .metadata(Map.of("delta", -2))
                        .build()));

        assertThat(jdbcTemplate.queryForObject("""
                SELECT before_state = '{"availableQty": 2, "reservedQty": 3}'::jsonb
                   AND after_state = '{"availableQty": 0, "reservedQty": 3}'::jsonb
                   AND metadata ->> 'delta' = '-2'
                  FROM mercato_iam.audit_logs WHERE audit_id = ?
                """, Boolean.class, written.auditId())).isTrue();
    }

    @Test
    void storesManualRefundFieldsWithoutProviderSecrets() {
        AuditLogRecord written = new TransactionTemplate(transactionManager).execute(status ->
                auditLogWriter.recordSuccess(entry().action("PAYMENT_REFUND_MANUAL_SETTLE").resourceType("refund")
                        .beforeState(Map.of("status", "FAILED", "targetDate", "2026-01-01"))
                        .afterState(Map.of("status", "SUCCESS", "settlementMethod", "MANUAL",
                                "externalReferenceNo", "REF-1", "providerToken", "secret"))
                        .metadata(Map.of("checkoutId", "c1", "paymentId", "p1", "providerCheck", "CHECKED"))
                        .build()));

        assertThat(jdbcTemplate.queryForObject("""
                SELECT before_state = '{"status": "FAILED"}'::jsonb
                   AND after_state = '{"status": "SUCCESS", "settlementMethod": "MANUAL",
                                       "externalReferenceNo": "REF-1"}'::jsonb
                   AND metadata ->> 'providerCheck' = 'CHECKED'
                  FROM mercato_iam.audit_logs WHERE audit_id = ?
                """, Boolean.class, written.auditId())).isTrue();
    }

    @Test
    void storesOrderStatesWithoutRecipientDetailsAndKeepsOrderNumberInMetadata() {
        AuditLogRecord written = new TransactionTemplate(transactionManager).execute(status ->
                auditLogWriter.recordSuccess(entry().action("ORDER_SHIP").resourceType("order")
                        .beforeState(Map.of("status", "PREPARING", "version", 2, "recipientPhone", "123"))
                        .afterState(Map.of("status", "SHIPPED", "version", 3, "carrier", "POST",
                                "trackingNumber", "TRACK-1", "shippingAddress", "Somewhere"))
                        .metadata(Map.of("orderNo", "ORD-1"))
                        .build()));

        assertThat(jdbcTemplate.queryForObject("""
                SELECT before_state = '{"status": "PREPARING", "version": 2}'::jsonb
                   AND after_state = '{"status": "SHIPPED", "version": 3,
                                       "carrier": "POST", "trackingNumber": "TRACK-1"}'::jsonb
                   AND metadata ->> 'orderNo' = 'ORD-1'
                  FROM mercato_iam.audit_logs WHERE audit_id = ?
                """, Boolean.class, written.auditId())).isTrue();
    }

    @Test
    void failedAuditSurvivesRollbackWhileSuccessAndItsClientInfoDoNot() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            auditLogWriter.recordSuccess(entry().ipAddress("192.0.2.1").build());
            assertThat(countClientInfo()).isEqualTo(1);
            auditLogWriter.recordFailed(entry().build());
            status.setRollbackOnly();
        });

        assertThat(jdbcTemplate.queryForList(
                "SELECT outcome FROM mercato_iam.audit_logs WHERE resource_id = ?", String.class, resourceId))
                .containsExactly("FAILED");
        assertThat(countClientInfo()).isZero();
    }

    @Test
    void countsFailedWritesOfRecordFailed() {
        double before = meterRegistry.counter("mercato_audit_write_failed_total").count();
        AuditLogEntry event = entry().keycloakEvent("kc_" + UUID.randomUUID(), Instant.now()).build();
        auditLogWriter.recordFailed(event);

        assertThatThrownBy(() -> auditLogWriter.recordFailed(event)).isInstanceOf(RuntimeException.class);

        assertThat(meterRegistry.counter("mercato_audit_write_failed_total").count()).isEqualTo(before + 1);
    }

    @Test
    void cleansControlCharactersAndRedactsTheReasonBeforeTruncatingIt() {
        double before = meterRegistry.counter(DefaultAuditLogWriter.SENSITIVE_FIELD_BLOCKED_METRIC).count();
        AuditLogRecord written = auditLogWriter.recordDenied(entry()
                .actorId("sub\r\n\u0085x")
                // Only the start of the token fits into the column, so it must be redacted before truncating.
                .reason("line1\r\nline2\tend\u0007 " + "x".repeat(480) + " Bearer " + "s3cr3t".repeat(20))
                .build());

        assertThat(written.actorId()).isEqualTo("subx");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT reason FROM mercato_iam.audit_logs WHERE audit_id = ?", String.class, written.auditId()))
                .isEqualTo(written.reason())
                .startsWith("line1 line2 end x")
                .contains(" Bearer [")
                .doesNotContain("s3cr3t")
                .hasSizeLessThanOrEqualTo(512);
        assertThat(meterRegistry.counter(DefaultAuditLogWriter.SENSITIVE_FIELD_BLOCKED_METRIC).count())
                .isEqualTo(before + 1);
    }

    @Test
    void purgeJobDeletesEverythingWhenThereIsMoreThanOneBatch() {
        jdbcTemplate.update("""
                WITH logs AS (
                    INSERT INTO mercato_iam.audit_logs (audit_id, actor_id, actor_role, actor_realm, action,
                        resource_type, resource_id, outcome, correlation_id, created_at)
                    SELECT gen_random_uuid(), 'a', 'NONE', 'r', 'TEST', 'test', ?, 'SUCCESS', 'c', now()
                    FROM generate_series(1, 2500)
                    RETURNING audit_id)
                INSERT INTO mercato_iam.audit_client_info (audit_id, ip_address, purge_after)
                SELECT audit_id, '192.0.2.1', now() - interval '1 day' FROM logs
                """, resourceId);
        assertThat(countClientInfo()).isEqualTo(2500);

        purgeJob.purgeExpired();

        assertThat(countClientInfo()).isZero();
    }

    @Test
    void purgeJobDeletesOnlyExpiredClientInfo() {
        auditLogWriter.recordDenied(entry().ipAddress("192.0.2.1").build());
        AuditLogRecord expired = auditLogWriter.recordDenied(entry().build());
        jdbcTemplate.update("""
                INSERT INTO mercato_iam.audit_client_info (audit_id, ip_address, purge_after)
                VALUES (?, '192.0.2.2', now() - interval '1 second')
                """, expired.auditId());

        purgeJob.purgeExpired();

        assertThat(jdbcTemplate.queryForList("""
                SELECT ip_address FROM mercato_iam.audit_client_info JOIN mercato_iam.audit_logs USING (audit_id)
                WHERE resource_id = ?
                """, String.class, resourceId)).containsExactly("192.0.2.1");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM mercato_iam.audit_logs WHERE resource_id = ?", Integer.class, resourceId))
                .isEqualTo(2);
    }

    private AuditLogEntry.Builder entry() {
        return AuditLogEntry.builder()
                .actorId("actor")
                .actorRole("NONE")
                .actorRealm("mercato-staff")
                .action("TEST")
                .resourceType("test")
                .resourceId(resourceId)
                .correlationId("corr-test");
    }

    private String recordKeycloakEvent(Instant occurredAt) {
        return auditLogWriter.recordFailed(
                entry().keycloakEvent("kc_" + UUID.randomUUID(), occurredAt).build()).auditId().toString();
    }

    private int countClientInfo() {
        return jdbcTemplate.queryForObject("""
                SELECT count(*) FROM mercato_iam.audit_client_info JOIN mercato_iam.audit_logs USING (audit_id)
                WHERE resource_id = ?
                """, Integer.class, resourceId);
    }

    private Map<String, Object> clientInfo(String correlationId) {
        return jdbcTemplate.queryForMap("""
                SELECT ip_address, user_agent, extract(epoch FROM purge_after - created_at)::bigint AS retention
                FROM mercato_iam.audit_client_info JOIN mercato_iam.audit_logs USING (audit_id)
                WHERE correlation_id = ?
                """, correlationId);
    }

    private void assertInvalidRequest(String query) throws Exception {
        HttpResponse<String> response = listAsAdmin(query);
        assertThat(response.statusCode()).as(query).isEqualTo(400);
        assertThat(objectMapper.readTree(response.body()).get("code").asString()).isEqualTo("INVALID_REQUEST");
    }

    private HttpResponse<String> listAsAdmin(String query) throws Exception {
        return send("GET", AUDIT_LOGS + "?" + query, token(STAFF_REALM, "mercato-staff", "ADMIN"),
                "corr-" + UUID.randomUUID());
    }

    private HttpResponse<String> send(String method, String path, String token, String correlationId)
            throws Exception {
        return httpClient.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody())
                .header("Authorization", "Bearer " + token)
                .header("X-Correlation-Id", correlationId)
                .header("User-Agent", "audit-test/1.0")
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private String token(String issuer, String audience, String role) throws Exception {
        Instant now = clock.instant();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), new JWTClaimsSet.Builder()
                .issuer(issuer)
                .audience(audience)
                .subject("audit-test-" + role)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(300)))
                .claim("realm_access", Map.of("roles", List.of(role)))
                .build());
        jwt.sign(new RSASSASigner(KEY_PAIR.getPrivate()));
        return jwt.serialize();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static KeyPair generateRsaKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to generate RSA key pair", ex);
        }
    }
}
