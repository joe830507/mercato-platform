package io.github.joe830507.mercato;

import static io.github.joe830507.mercato.iam.internal.jooq.Tables.SELLERS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogRecord;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuditOutcome;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.api.MercatoRole;
import io.github.joe830507.mercato.iam.internal.audit.AuditLogRepository;
import io.github.joe830507.mercato.iam.internal.audit.DefaultAuditLogWriter;
import io.github.joe830507.mercato.iam.internal.outbox.AdminOutboxReplayService;
import io.github.joe830507.mercato.iam.internal.security.CorrelationIdFilter;
import io.github.joe830507.mercato.iam.internal.security.IamSecurityConfiguration;
import io.github.joe830507.mercato.iam.internal.security.MercatoAccessDeniedHandler;
import io.github.joe830507.mercato.iam.internal.security.MercatoAuthenticationEntryPoint;
import io.github.joe830507.mercato.iam.internal.security.MercatoJwtDecoderRegistry;
import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.github.joe830507.mercato.libs.outbox.OutboxEvent;
import io.github.joe830507.mercato.libs.outbox.OutboxReplayService;
import io.github.joe830507.mercato.libs.outbox.OutboxStatus;
import io.github.joe830507.mercato.libs.outbox.OutboxWriter;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.assertj.core.api.SoftAssertions;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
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
                "management.opentelemetry.logging.export.otlp.enabled=false",
                "mercato.security.buyer.issuer-uri=" + IamSecurityAndAuditIntegrationTest.BUYER_ISSUER,
                "mercato.security.buyer.expected-audience=" + IamSecurityAndAuditIntegrationTest.BUYER_AUDIENCE,
                "mercato.security.staff.issuer-uri=" + IamSecurityAndAuditIntegrationTest.STAFF_ISSUER,
                "mercato.security.staff.expected-audience=" + IamSecurityAndAuditIntegrationTest.STAFF_AUDIENCE
        }
)
class IamSecurityAndAuditIntegrationTest {

    static final String BUYER_ISSUER = "https://auth.mercato.test/realms/mercato-buyer";
    static final String STAFF_ISSUER = "https://auth.mercato.test/realms/mercato-staff";
    static final String BUYER_AUDIENCE = "mercato-buyer";
    static final String STAFF_AUDIENCE = "mercato-staff";

    private static final KeyPair BUYER_KEY_PAIR = generateRsaKeyPair();
    private static final KeyPair STAFF_KEY_PAIR = generateRsaKeyPair();
    private static final KeyPair UNTRUSTED_KEY_PAIR = generateRsaKeyPair();
    private static final AtomicBoolean SIMULATE_JWKS_UNAVAILABLE = new AtomicBoolean(false);

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class EphemeralRsaJwtDecoderConfig {

        @Bean
        @Primary
        MercatoJwtDecoderRegistry testJwtDecoderRegistry(Clock clock) {
            NimbusJwtDecoder buyerDecoder = NimbusJwtDecoder
                    .withPublicKey((RSAPublicKey) BUYER_KEY_PAIR.getPublic())
                    .build();
            buyerDecoder.setJwtValidator(
                    IamSecurityConfiguration.buildTokenValidator(BUYER_ISSUER, BUYER_AUDIENCE, clock)
            );

            NimbusJwtDecoder staffDecoder = NimbusJwtDecoder
                    .withPublicKey((RSAPublicKey) STAFF_KEY_PAIR.getPublic())
                    .build();
            staffDecoder.setJwtValidator(
                    IamSecurityConfiguration.buildTokenValidator(STAFF_ISSUER, STAFF_AUDIENCE, clock)
            );

            Map<String, JwtDecoder> decoders = Map.of(
                    BUYER_ISSUER, wrapJwksFailureToggle(buyerDecoder),
                    STAFF_ISSUER, wrapJwksFailureToggle(staffDecoder)
            );
            return issuer -> Optional.ofNullable(decoders.get(issuer));
        }

        private static JwtDecoder wrapJwksFailureToggle(JwtDecoder delegate) {
            return token -> {
                if (SIMULATE_JWKS_UNAVAILABLE.get()) {
                    throw new JwtException("Simulated JWKS endpoint outage", new IOException("Connection refused"));
                }
                return delegate.decode(token);
            };
        }

        @Bean
        BoomProbeController boomProbeController() {
            return new BoomProbeController();
        }
    }

    @RestController
    static class BoomProbeController {

        @GetMapping("/api/v1/admin/test-boom")
        String boom() {
            throw new RuntimeException("secret-db-password-leak");
        }

        @GetMapping("/api/v1/admin/test-illegal-state")
        String illegalState() {
            throw new IllegalStateException("server-side bug");
        }

        @GetMapping("/api/v1/admin/test-parameter")
        String parameter(HttpServletRequest request) {
            return "query=" + request.getParameter("query") + " body=" + request.getParameter("body");
        }
    }

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private Clock clock;

    @Autowired
    private OutboxWriter outboxWriter;

    @Autowired
    private OutboxReplayService outboxReplayService;

    @Autowired
    private AuditLogWriter auditLogWriter;

    @Autowired
    private AdminOutboxReplayService adminOutboxReplayService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private MeterRegistry meterRegistry;

    @Test
    void unauthenticatedRequestsReturn401ProblemDetailWithoutWritingAuditLog() throws Exception {
        double failuresBefore = meterRegistry.counter(MercatoAuthenticationEntryPoint.AUTH_FAILURE_METRIC).count();

        for (String path : List.of("/api/v1/me", "/api/v1/admin/audit-logs", "/api/v1/admin/outbox/events?status=FAILED", "/v3/api-docs", "/api/unconfigured/path")) {
            String corrId = "corr-unauth-" + UUID.randomUUID();
            HttpResponse<String> response = get(path, null, corrId);
            assertThat(response.statusCode()).as("GET %s without token", path).isEqualTo(401);
            assertProblemDetail(response, 401, "UNAUTHENTICATED", corrId);
            assertNoAuditLogForCorrelation(corrId);
        }

        String replayCorr = "corr-unauth-replay-" + UUID.randomUUID();
        HttpResponse<String> replayResponse = post(
                "/api/v1/admin/outbox/" + UUID.randomUUID() + "/replay",
                null,
                "{\"reason\":\"unauth\"}",
                replayCorr
        );
        assertThat(replayResponse.statusCode()).isEqualTo(401);
        assertProblemDetail(replayResponse, 401, "UNAUTHENTICATED", replayCorr);
        assertNoAuditLogForCorrelation(replayCorr);

        double failuresAfter = meterRegistry.counter(MercatoAuthenticationEntryPoint.AUTH_FAILURE_METRIC).count();
        assertThat(failuresAfter).isGreaterThanOrEqualTo(failuresBefore + 6.0);
    }

    @Test
    void malformedCorrelationIdHeaderIsReplacedWithAutoGeneratedId() throws Exception {
        String maliciousHeader = "bad header <script>alert(1)</script>";
        HttpResponse<String> response = get("/api/v1/me", null, maliciousHeader);
        assertThat(response.statusCode()).isEqualTo(401);

        String responseCorr = response.headers().firstValue(CorrelationIdFilter.HEADER_NAME).orElse("");
        assertThat(responseCorr)
                .startsWith("req_")
                .doesNotContain("<script>", " ");
        assertThat(CorrelationIdFilter.isValid(responseCorr)).isTrue();
        assertProblemDetail(response, 401, "UNAUTHENTICATED", responseCorr);
    }

    @Test
    void jwksUnavailableReturns503ServiceUnavailableFailClosed() throws Exception {
        String staffToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-503", List.of("ADMIN"), clock.instant().plusSeconds(300));
        String corrId = "corr-jwks-503-" + UUID.randomUUID();

        SIMULATE_JWKS_UNAVAILABLE.set(true);
        try {
            HttpResponse<String> response = get("/api/v1/admin/audit-logs", staffToken, corrId);
            assertThat(response.statusCode()).isEqualTo(503);
            assertProblemDetail(response, 503, "SERVICE_UNAVAILABLE", corrId);
            assertNoAuditLogForCorrelation(corrId);
        } finally {
            SIMULATE_JWKS_UNAVAILABLE.set(false);
        }
    }

    @Test
    void tokenClockSkewToleranceIs30Seconds() throws Exception {
        // Expired 15s ago -> within 30s skew tolerance -> accepted
        String withinSkewToken = signToken(
                BUYER_KEY_PAIR,
                BUYER_ISSUER,
                BUYER_AUDIENCE,
                "buyer-skew-ok",
                List.of("BUYER"),
                clock.instant().minusSeconds(15)
        );
        HttpResponse<String> okResp = get("/api/v1/me", withinSkewToken, "corr-skew-ok");
        assertThat(okResp.statusCode()).isEqualTo(200);

        // Expired 45s ago -> beyond 30s skew tolerance -> rejected 401 UNAUTHENTICATED
        String beyondSkewToken = signToken(
                BUYER_KEY_PAIR,
                BUYER_ISSUER,
                BUYER_AUDIENCE,
                "buyer-skew-expired",
                List.of("BUYER"),
                clock.instant().minusSeconds(45)
        );
        String expiredCorr = "corr-skew-expired-" + UUID.randomUUID();
        HttpResponse<String> expiredResp = get("/api/v1/me", beyondSkewToken, expiredCorr);
        assertThat(expiredResp.statusCode()).isEqualTo(401);
        assertProblemDetail(expiredResp, 401, "UNAUTHENTICATED", expiredCorr);
    }

    @Test
    void buyerCanAccessOwnResourcesAndGets404ForOtherBuyerAnd403WithDeniedAuditForAdmin() throws Exception {
        String buyerToken = signToken(BUYER_KEY_PAIR, BUYER_ISSUER, BUYER_AUDIENCE, "buyer-100", List.of("BUYER"), clock.instant().plusSeconds(300));

        HttpResponse<String> meResp = get("/api/v1/me", buyerToken, "corr-buyer-me");
        assertThat(meResp.statusCode()).isEqualTo(200);
        JsonNode meJson = objectMapper.readTree(meResp.body());
        assertThat(meJson.get("accountId").asText()).isEqualTo("buyer-100");
        assertThat(meJson.get("realm").asText()).isEqualTo("mercato-buyer");

        HttpResponse<String> ownProfile = get("/api/v1/buyers/buyer-100/profile", buyerToken, "corr-buyer-own");
        assertThat(ownProfile.statusCode()).isEqualTo(200);

        String otherCorr = "corr-buyer-other-" + UUID.randomUUID();
        HttpResponse<String> otherProfile = get("/api/v1/buyers/buyer-999/profile", buyerToken, otherCorr);
        assertThat(otherProfile.statusCode()).isEqualTo(404);
        assertProblemDetail(otherProfile, 404, "NOT_FOUND", otherCorr);

        String adminDenyCorr = "corr-buyer-admin-deny-" + UUID.randomUUID();
        HttpResponse<String> adminResp = get("/api/v1/admin/audit-logs", buyerToken, adminDenyCorr);
        assertThat(adminResp.statusCode()).isEqualTo(403);
        assertProblemDetail(adminResp, 403, "FORBIDDEN", adminDenyCorr);
        assertDeniedAuditRecorded(adminDenyCorr, "buyer-100", "BUYER", "mercato-buyer", "GET /api/v1/admin/audit-logs");

        UUID eventId = UUID.randomUUID();
        String replayDenyCorr = "corr-buyer-replay-deny-" + UUID.randomUUID();
        HttpResponse<String> replayResp = post(
                "/api/v1/admin/outbox/" + eventId + "/replay",
                buyerToken,
                "{\"reason\":\"buyer attempt\"}",
                replayDenyCorr
        );
        assertThat(replayResp.statusCode()).isEqualTo(403);
        assertProblemDetail(replayResp, 403, "FORBIDDEN", replayDenyCorr);
        assertDeniedAuditRecorded(replayDenyCorr, "buyer-100", "BUYER", "mercato-buyer", "POST /api/v1/admin/outbox/" + eventId + "/replay");
    }

    @Test
    void buyerTokenWithForgedAdminClaimIsStillRejectedWith403AndDeniedAuditLog() throws Exception {
        String forgedBuyerToken = signToken(
                BUYER_KEY_PAIR,
                BUYER_ISSUER,
                BUYER_AUDIENCE,
                "buyer-forged-admin",
                List.of("BUYER", "ADMIN", "OPERATOR"),
                clock.instant().plusSeconds(300)
        );

        String corrId = "corr-forged-admin-" + UUID.randomUUID();
        HttpResponse<String> adminResp = get("/api/v1/admin/audit-logs", forgedBuyerToken, corrId);
        assertThat(adminResp.statusCode()).isEqualTo(403);
        assertProblemDetail(adminResp, 403, "FORBIDDEN", corrId);
        assertDeniedAuditRecorded(corrId, "buyer-forged-admin", "BUYER", "mercato-buyer", "GET /api/v1/admin/audit-logs");

        UUID eventId = UUID.randomUUID();
        String replayCorrId = "corr-forged-replay-" + UUID.randomUUID();
        HttpResponse<String> replayResp = post(
                "/api/v1/admin/outbox/" + eventId + "/replay",
                forgedBuyerToken,
                "{\"reason\":\"forged\"}",
                replayCorrId
        );
        assertThat(replayResp.statusCode()).isEqualTo(403);
        assertProblemDetail(replayResp, 403, "FORBIDDEN", replayCorrId);
        assertDeniedAuditRecorded(replayCorrId, "buyer-forged-admin", "BUYER", "mercato-buyer", "POST /api/v1/admin/outbox/" + eventId + "/replay");
    }

    @Test
    void staffTokenCannotAccessBuyerEndpointsAndUnknownRoutesAreDeniedByDefault() throws Exception {
        String adminToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-admin-1", List.of("ADMIN", "BUYER"), clock.instant().plusSeconds(300));

        String buyerRouteCorr = "corr-staff-to-buyer-" + UUID.randomUUID();
        HttpResponse<String> buyerResp = get("/api/v1/me", adminToken, buyerRouteCorr);
        assertThat(buyerResp.statusCode()).isEqualTo(403);
        assertProblemDetail(buyerResp, 403, "FORBIDDEN", buyerRouteCorr);
        assertNoAuditLogForCorrelation(buyerRouteCorr);

        String unknownRouteCorr = "corr-default-deny-" + UUID.randomUUID();
        HttpResponse<String> unknownResp = get("/api/unknown/route", adminToken, unknownRouteCorr);
        assertThat(unknownResp.statusCode()).isEqualTo(403);
        assertProblemDetail(unknownResp, 403, "FORBIDDEN", unknownRouteCorr);
        assertNoAuditLogForCorrelation(unknownRouteCorr);
    }

    @Test
    void staffOperatorCanQueryFailedOutboxWithCursorPaginationWithoutPayloadButCannotReplay() throws Exception {
        String operatorToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-op-1", List.of("OPERATOR"), clock.instant().plusSeconds(300));
        UUID failed1 = insertOutboxEvent(OutboxStatus.FAILED);
        UUID failed2 = insertOutboxEvent(OutboxStatus.FAILED);
        UUID failed3 = insertOutboxEvent(OutboxStatus.FAILED);

        HttpResponse<String> auditListResp = get("/api/v1/admin/audit-logs?size=5", operatorToken, "corr-op-audit-read");
        assertThat(auditListResp.statusCode()).isEqualTo(403);

        // Non-FAILED status or missing status or size > 100 or size <= 0 -> 400 INVALID_REQUEST
        String badStatusCorr = "corr-bad-status-" + UUID.randomUUID();
        HttpResponse<String> badStatusResp = get("/api/v1/admin/outbox/events?status=PENDING", operatorToken, badStatusCorr);
        assertThat(badStatusResp.statusCode()).isEqualTo(400);
        assertProblemDetail(badStatusResp, 400, "INVALID_REQUEST", badStatusCorr);

        String missingStatusCorr = "corr-missing-status-" + UUID.randomUUID();
        HttpResponse<String> missingStatusResp = get("/api/v1/admin/outbox/events", operatorToken, missingStatusCorr);
        assertThat(missingStatusResp.statusCode()).isEqualTo(400);
        assertProblemDetail(missingStatusResp, 400, "INVALID_REQUEST", missingStatusCorr);

        String badSizeCorr = "corr-bad-size-" + UUID.randomUUID();
        HttpResponse<String> badSizeResp = get("/api/v1/admin/outbox/events?status=FAILED&size=101", operatorToken, badSizeCorr);
        assertThat(badSizeResp.statusCode()).isEqualTo(400);
        assertProblemDetail(badSizeResp, 400, "INVALID_REQUEST", badSizeCorr);

        String zeroAuditSizeCorr = "corr-zero-audit-size-" + UUID.randomUUID();
        String adminToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-admin-size", List.of("ADMIN"), clock.instant().plusSeconds(300));
        HttpResponse<String> zeroAuditSizeResp = get("/api/v1/admin/audit-logs?size=0", adminToken, zeroAuditSizeCorr);
        assertThat(zeroAuditSizeResp.statusCode()).isEqualTo(400);
        assertProblemDetail(zeroAuditSizeResp, 400, "INVALID_REQUEST", zeroAuditSizeCorr);

        // Cursor pagination newest-first without payload
        HttpResponse<String> page1Resp = get("/api/v1/admin/outbox/events?status=FAILED&size=2", operatorToken, "corr-op-page1");
        assertThat(page1Resp.statusCode()).isEqualTo(200);
        assertThat(page1Resp.body()).doesNotContain("\"payload\"");
        JsonNode page1 = objectMapper.readTree(page1Resp.body());
        assertThat(page1.get("items").size()).isEqualTo(2);
        assertThat(page1.get("hasMore").asBoolean()).isTrue();
        String nextCursor = page1.get("nextCursor").asText();
        assertThat(nextCursor).isNotBlank();

        long seq0 = page1.get("items").get(0).get("sequenceId").asLong();
        long seq1 = page1.get("items").get(1).get("sequenceId").asLong();
        assertThat(seq0).isGreaterThan(seq1);

        HttpResponse<String> page2Resp = get(
                "/api/v1/admin/outbox/events?status=FAILED&size=2&cursor=" + URLEncoder.encode(nextCursor, StandardCharsets.UTF_8),
                operatorToken,
                "corr-op-page2"
        );
        assertThat(page2Resp.statusCode()).isEqualTo(200);
        JsonNode page2 = objectMapper.readTree(page2Resp.body());
        assertThat(page2.get("items").size()).isGreaterThanOrEqualTo(1);
        long seq2 = page2.get("items").get(0).get("sequenceId").asLong();
        assertThat(seq1).isGreaterThan(seq2);

        List<String> collectedIds = new ArrayList<>();
        page1.get("items").forEach(n -> collectedIds.add(n.get("eventId").asText()));
        page2.get("items").forEach(n -> collectedIds.add(n.get("eventId").asText()));
        assertThat(collectedIds).contains(failed3.toString(), failed2.toString(), failed1.toString());

        // OPERATOR cannot replay -> 403 + DENIED audit
        String denyCorr = "corr-op-replay-deny-" + UUID.randomUUID();
        HttpResponse<String> replayResp = post(
                "/api/v1/admin/outbox/" + failed3 + "/replay",
                operatorToken,
                "{\"reason\":\"operator tried replay\"}",
                denyCorr
        );
        assertThat(replayResp.statusCode()).isEqualTo(403);
        assertProblemDetail(replayResp, 403, "FORBIDDEN", denyCorr);
        assertDeniedAuditRecorded(denyCorr, "staff-op-1", "OPS_ADMIN", "mercato-staff", "POST /api/v1/admin/outbox/" + failed3 + "/replay");

        String currentStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM mercato_outbox.outbox_events WHERE event_id = ?",
                String.class,
                failed3
        );
        assertThat(currentStatus).isEqualTo("FAILED");
    }

    @Test
    void staffAdminCanQueryFailedEventsAndReplayAtomicallyWithSuccessAuditLog() throws Exception {
        UUID eventId = insertOutboxEvent(OutboxStatus.FAILED);
        String adminToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-admin-replay", List.of("ADMIN"), clock.instant().plusSeconds(300));

        HttpResponse<String> listResp = get("/api/v1/admin/outbox/events?status=FAILED&size=50", adminToken, "corr-admin-outbox-list");
        assertThat(listResp.statusCode()).isEqualTo(200);
        assertThat(listResp.body()).contains(eventId.toString()).doesNotContain("\"payload\"");

        String corrId = "corr-admin-replay-ok-" + UUID.randomUUID();
        HttpResponse<String> response = post(
                "/api/v1/admin/outbox/" + eventId + "/replay",
                adminToken,
                "{\"reason\":\"downstream recovered\"}",
                corrId
        );
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode body = objectMapper.readTree(response.body());
        assertThat(body.get("eventId").asText()).isEqualTo(eventId.toString());
        assertThat(body.get("status").asText()).isEqualTo("PENDING");
        assertThat(body.get("retryCount").asInt()).isEqualTo(0);

        Map<String, Object> outboxRow = jdbcTemplate.queryForMap(
                "SELECT status, retry_count, last_error FROM mercato_outbox.outbox_events WHERE event_id = ?",
                eventId
        );
        assertThat(outboxRow.get("status")).isEqualTo("PENDING");
        assertThat(outboxRow.get("retry_count")).isEqualTo(0);
        assertThat(outboxRow.get("last_error")).isNull();

        Map<String, Object> auditRow = jdbcTemplate.queryForMap(
                """
                SELECT actor_id, actor_role, actor_realm, action, resource_type, resource_id,
                       outcome, before_state::text AS before_state, after_state::text AS after_state,
                       reason, correlation_id
                FROM mercato_iam.audit_logs
                WHERE correlation_id = ?
                """,
                corrId
        );
        assertThat(auditRow.get("actor_id")).isEqualTo("staff-admin-replay");
        assertThat(auditRow.get("actor_role")).isEqualTo("SUPER_ADMIN");
        assertThat(auditRow.get("actor_realm")).isEqualTo("mercato-staff");
        assertThat(auditRow.get("action")).isEqualTo("OUTBOX_EVENT_REPLAY");
        assertThat(auditRow.get("resource_type")).isEqualTo("outbox_event");
        assertThat(auditRow.get("resource_id")).isEqualTo(eventId.toString());
        assertThat(auditRow.get("outcome")).isEqualTo("SUCCESS");
        assertThat(auditRow.get("before_state").toString()).contains("FAILED");
        assertThat(auditRow.get("after_state").toString()).contains("PENDING");
        assertThat(auditRow.get("reason")).isEqualTo("downstream recovered");
    }

    @Test
    void staffAdminReplayReturns409EventNotFailedAnd404NotFoundWithDeniedAuditRows() throws Exception {
        UUID pendingEventId = insertOutboxEvent(OutboxStatus.PENDING);
        String adminToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-admin-409", List.of("ADMIN"), clock.instant().plusSeconds(300));

        String conflictCorr = "corr-admin-replay-409-" + UUID.randomUUID();
        HttpResponse<String> conflictResp = post(
                "/api/v1/admin/outbox/" + pendingEventId + "/replay",
                adminToken,
                "{\"reason\":\"retry pending\"}",
                conflictCorr
        );
        assertThat(conflictResp.statusCode()).isEqualTo(409);
        assertProblemDetail(conflictResp, 409, "EVENT_NOT_FAILED", conflictCorr);

        List<Map<String, Object>> conflictAudits = jdbcTemplate.queryForList(
                "SELECT outcome, resource_id FROM mercato_iam.audit_logs WHERE correlation_id = ?",
                conflictCorr
        );
        assertThat(conflictAudits).hasSize(1);
        assertThat(conflictAudits.getFirst().get("outcome")).isEqualTo("DENIED");
        assertThat(conflictAudits.getFirst().get("resource_id")).isEqualTo(pendingEventId.toString());

        UUID missingId = UUID.randomUUID();
        String missingCorr = "corr-admin-replay-404-" + UUID.randomUUID();
        HttpResponse<String> missingResp = post(
                "/api/v1/admin/outbox/" + missingId + "/replay",
                adminToken,
                "{\"reason\":\"missing\"}",
                missingCorr
        );
        assertThat(missingResp.statusCode()).isEqualTo(404);
        assertProblemDetail(missingResp, 404, "NOT_FOUND", missingCorr);

        List<Map<String, Object>> missingAudits = jdbcTemplate.queryForList(
                "SELECT outcome, resource_id FROM mercato_iam.audit_logs WHERE correlation_id = ?",
                missingCorr
        );
        assertThat(missingAudits).hasSize(1);
        assertThat(missingAudits.getFirst().get("outcome")).isEqualTo("DENIED");
        assertThat(missingAudits.getFirst().get("resource_id")).isEqualTo(missingId.toString());
    }

    @Test
    void auditWriteFailurePreservesRejectionAndIncrementsMercatoAuditWriteFailedTotal() throws Exception {
        AuditLogWriter failingWriter = new AuditLogWriter() {
            @Override
            public AuditLogRecord recordSuccess(AuditLogEntry entry) {
                throw new IllegalStateException("Simulated audit DB failure");
            }

            @Override
            public AuditLogRecord recordDenied(AuditLogEntry entry) {
                throw new IllegalStateException("Simulated audit DB failure");
            }

            @Override
            public AuditLogRecord recordFailed(AuditLogEntry entry) {
                throw new IllegalStateException("Simulated audit DB failure");
            }
        };

        double before = meterRegistry.counter(MercatoAccessDeniedHandler.AUDIT_WRITE_FAILED_METRIC).count();
        MercatoAccessDeniedHandler handler = new MercatoAccessDeniedHandler(failingWriter, objectMapper, meterRegistry);

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/admin/audit-logs");
        request.setAttribute(CorrelationIdFilter.REQUEST_ATTRIBUTE, "corr-audit-fail-test");
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.handle(request, response, new AccessDeniedException("denied"));

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentType()).startsWith("application/problem+json");
        JsonNode body = objectMapper.readTree(response.getContentAsString());
        assertThat(body.get("code").asText()).isEqualTo("FORBIDDEN");
        assertThat(body.get("correlationId").asText()).isEqualTo("corr-audit-fail-test");

        double after = meterRegistry.counter(MercatoAccessDeniedHandler.AUDIT_WRITE_FAILED_METRIC).count();
        assertThat(after).isEqualTo(before + 1.0);
    }

    @Test
    void uncaughtControllerExceptionReturns500InternalErrorWithoutLeakingDetailsOrWritingFakeDeniedAudit() throws Exception {
        String adminToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-admin-500", List.of("ADMIN"), clock.instant().plusSeconds(300));
        String corrId = "corr-uncaught-500-" + UUID.randomUUID();

        HttpResponse<String> response = get("/api/v1/admin/test-boom", adminToken, corrId);
        assertThat(response.statusCode()).isEqualTo(500);
        assertProblemDetail(response, 500, "INTERNAL_ERROR", corrId);
        assertThat(response.body()).doesNotContain("secret-db-password-leak", "RuntimeException");
        assertNoAuditLogForCorrelation(corrId);
    }

    @Test
    void malformedJsonAndOversizedReplayReasonReturn400InvalidRequest() throws Exception {
        String adminToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-admin-400", List.of("ADMIN"), clock.instant().plusSeconds(300));
        UUID eventId = insertOutboxEvent(OutboxStatus.FAILED);

        String malformedCorr = "corr-malformed-json-" + UUID.randomUUID();
        HttpResponse<String> malformedResp = post(
                "/api/v1/admin/outbox/" + eventId + "/replay",
                adminToken,
                "{invalid json",
                malformedCorr
        );
        assertThat(malformedResp.statusCode()).isEqualTo(400);
        assertProblemDetail(malformedResp, 400, "INVALID_REQUEST", malformedCorr);

        String longReasonCorr = "corr-long-reason-" + UUID.randomUUID();
        String oversizedReason = "r".repeat(513);
        HttpResponse<String> longReasonResp = post(
                "/api/v1/admin/outbox/" + eventId + "/replay",
                adminToken,
                "{\"reason\":\"" + oversizedReason + "\"}",
                longReasonCorr
        );
        assertThat(longReasonResp.statusCode()).isEqualTo(400);
        assertProblemDetail(longReasonResp, 400, "INVALID_REQUEST", longReasonCorr);
    }

    @Test
    void longAdminUriDeniedByBuyerIsTruncatedAndPersistedWithoutAuditFailureAlert() throws Exception {
        String buyerToken = signToken(BUYER_KEY_PAIR, BUYER_ISSUER, BUYER_AUDIENCE, "buyer-long-uri", List.of("BUYER"), clock.instant().plusSeconds(300));
        String longPath = "/api/v1/admin/" + "a".repeat(220);
        String corrId = "corr-long-uri-" + UUID.randomUUID();

        double auditFailedBefore = meterRegistry.counter(MercatoAccessDeniedHandler.AUDIT_WRITE_FAILED_METRIC).count();

        HttpResponse<String> response = get(longPath, buyerToken, corrId);
        assertThat(response.statusCode()).isEqualTo(403);
        assertProblemDetail(response, 403, "FORBIDDEN", corrId);

        Map<String, Object> auditRow = jdbcTemplate.queryForMap(
                """
                SELECT actor_id, outcome, resource_id, metadata::text AS metadata
                FROM mercato_iam.audit_logs
                WHERE correlation_id = ?
                """,
                corrId
        );
        assertThat(auditRow.get("actor_id")).isEqualTo("buyer-long-uri");
        assertThat(auditRow.get("outcome")).isEqualTo(AuditOutcome.DENIED.name());
        assertThat(auditRow.get("resource_id").toString().length()).isLessThanOrEqualTo(128);
        JsonNode metadataNode = objectMapper.readTree(auditRow.get("metadata").toString());
        assertThat(metadataNode.get("path").asText().length()).isLessThanOrEqualTo(1024);

        double auditFailedAfter = meterRegistry.counter(MercatoAccessDeniedHandler.AUDIT_WRITE_FAILED_METRIC).count();
        assertThat(auditFailedAfter).isEqualTo(auditFailedBefore);
    }

    @Test
    void actuatorHealthAllowsGetOnly() throws Exception {
        HttpResponse<String> getResp = get("/actuator/health", null, "corr-health-get");
        assertThat(getResp.statusCode()).isEqualTo(200);

        String postCorr = "corr-health-post-" + UUID.randomUUID();
        HttpResponse<String> postResp = post("/actuator/health", null, "{}", postCorr);
        assertThat(postResp.statusCode()).isEqualTo(401);
        assertProblemDetail(postResp, 401, "UNAUTHENTICATED", postCorr);
    }

    @Test
    void mvc4xxHandlersReturnCleanProblemDetailAndAuditAuthenticatedAdmin404And405() throws Exception {
        // Anonymous public path miss -> 404 NOT_FOUND (not 500)
        String anon404Corr = "corr-anon-404-" + UUID.randomUUID();
        HttpResponse<String> anon404 = get("/api/v1/products/none/unregistered", null, anon404Corr);
        assertThat(anon404.statusCode()).isEqualTo(404);
        assertProblemDetail(anon404, 404, "NOT_FOUND", anon404Corr);
        assertNoAuditLogForCorrelation(anon404Corr);

        // Authenticated OPERATOR hitting unknown admin path -> 404 NOT_FOUND + DENIED audit row
        String operatorToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-op-404", List.of("OPERATOR"), clock.instant().plusSeconds(300));
        String admin404Corr = "corr-admin-404-" + UUID.randomUUID();
        HttpResponse<String> admin404 = get("/api/v1/admin/does-not-exist", operatorToken, admin404Corr);
        assertThat(admin404.statusCode()).isEqualTo(404);
        assertProblemDetail(admin404, 404, "NOT_FOUND", admin404Corr);
        assertDeniedAuditRecorded(admin404Corr, "staff-op-404", "OPS_ADMIN", "mercato-staff", "GET /api/v1/admin/does-not-exist");

        // Wrong HTTP method on admin route -> 405 METHOD_NOT_ALLOWED + Allow header + DENIED audit row
        String adminToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-admin-405", List.of("ADMIN"), clock.instant().plusSeconds(300));
        String admin405Corr = "corr-admin-405-" + UUID.randomUUID();
        HttpRequest deleteReq = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/admin/audit-logs"))
                .header("X-Correlation-Id", admin405Corr)
                .header("Authorization", "Bearer " + adminToken)
                .DELETE()
                .build();
        HttpResponse<String> admin405 = httpClient.send(deleteReq, HttpResponse.BodyHandlers.ofString());
        assertThat(admin405.statusCode()).isEqualTo(405);
        assertThat(admin405.headers().firstValue("Allow")).isPresent();
        assertProblemDetail(admin405, 405, "METHOD_NOT_ALLOWED", admin405Corr);
        assertDeniedAuditRecorded(admin405Corr, "staff-admin-405", "SUPER_ADMIN", "mercato-staff", "DELETE /api/v1/admin/audit-logs");

        // Unsupported Content-Type -> 415 UNSUPPORTED_MEDIA_TYPE
        String admin415Corr = "corr-admin-415-" + UUID.randomUUID();
        HttpRequest textPost = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/admin/outbox/" + UUID.randomUUID() + "/replay"))
                .header("X-Correlation-Id", admin415Corr)
                .header("Authorization", "Bearer " + adminToken)
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString("plain text"))
                .build();
        HttpResponse<String> admin415 = httpClient.send(textPost, HttpResponse.BodyHandlers.ofString());
        assertThat(admin415.statusCode()).isEqualTo(415);
        assertProblemDetail(admin415, 415, "UNSUPPORTED_MEDIA_TYPE", admin415Corr);
    }

    @Test
    void longJwtSubjectTruncatesCleanlyInAuditLogsAndNulInSubjectReturns401() throws Exception {
        String longSub = "staff-" + "x".repeat(194);
        String longSubToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, longSub, List.of("ADMIN"), clock.instant().plusSeconds(300));

        // 200 replay with 200-char sub
        UUID failedEventId = insertOutboxEvent(OutboxStatus.FAILED);
        String okCorr = "corr-long-sub-200-" + UUID.randomUUID();
        HttpResponse<String> okResp = post("/api/v1/admin/outbox/" + failedEventId + "/replay", longSubToken, "{\"reason\":\"ok\"}", okCorr);
        assertThat(okResp.statusCode()).isEqualTo(200);
        Map<String, Object> okAudit = jdbcTemplate.queryForMap(
                "SELECT actor_id, outcome FROM mercato_iam.audit_logs WHERE correlation_id = ?", okCorr
        );
        assertThat(okAudit.get("actor_id").toString()).hasSize(128);
        assertThat(okAudit.get("outcome")).isEqualTo("SUCCESS");

        // 409 replay with 200-char sub
        UUID pendingEventId = insertOutboxEvent(OutboxStatus.PENDING);
        String conflictCorr = "corr-long-sub-409-" + UUID.randomUUID();
        HttpResponse<String> conflictResp = post("/api/v1/admin/outbox/" + pendingEventId + "/replay", longSubToken, "{\"reason\":\"pending\"}", conflictCorr);
        assertThat(conflictResp.statusCode()).isEqualTo(409);
        assertProblemDetail(conflictResp, 409, "EVENT_NOT_FAILED", conflictCorr);
        Map<String, Object> conflictAudit = jdbcTemplate.queryForMap(
                "SELECT actor_id, outcome FROM mercato_iam.audit_logs WHERE correlation_id = ?", conflictCorr
        );
        assertThat(conflictAudit.get("actor_id").toString()).hasSize(128);
        assertThat(conflictAudit.get("outcome")).isEqualTo("DENIED");

        // 404 replay with 200-char sub
        String missingCorr = "corr-long-sub-404-" + UUID.randomUUID();
        HttpResponse<String> missingResp = post("/api/v1/admin/outbox/" + UUID.randomUUID() + "/replay", longSubToken, "{\"reason\":\"missing\"}", missingCorr);
        assertThat(missingResp.statusCode()).isEqualTo(404);
        assertProblemDetail(missingResp, 404, "NOT_FOUND", missingCorr);
        Map<String, Object> missingAudit = jdbcTemplate.queryForMap(
                "SELECT actor_id, outcome FROM mercato_iam.audit_logs WHERE correlation_id = ?", missingCorr
        );
        assertThat(missingAudit.get("actor_id").toString()).hasSize(128);
        assertThat(missingAudit.get("outcome")).isEqualTo("DENIED");

        // NUL byte in sub -> clean 401 UNAUTHENTICATED with zero audit rows
        String nulSubToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "bad\u0000sub", List.of("ADMIN"), clock.instant().plusSeconds(300));
        String nulCorr = "corr-nul-sub-" + UUID.randomUUID();
        HttpResponse<String> nulResp = get("/api/v1/admin/audit-logs", nulSubToken, nulCorr);
        assertThat(nulResp.statusCode()).isEqualTo(401);
        assertProblemDetail(nulResp, 401, "UNAUTHENTICATED", nulCorr);
        assertNoAuditLogForCorrelation(nulCorr);
    }

    @Test
    void replayReasonRejectsNulAndSanitizesCrlfWhileLoggingCorrelationId() throws Exception {
        String adminToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-admin-log", List.of("ADMIN"), clock.instant().plusSeconds(300));
        UUID failedEventId = insertOutboxEvent(OutboxStatus.FAILED);

        // NUL in reason -> 400 INVALID_REQUEST
        String nulReasonCorr = "corr-nul-reason-" + UUID.randomUUID();
        HttpResponse<String> nulReasonResp = post(
                "/api/v1/admin/outbox/" + failedEventId + "/replay",
                adminToken,
                "{\"reason\":\"bad\\u0000reason\"}",
                nulReasonCorr
        );
        assertThat(nulReasonResp.statusCode()).isEqualTo(400);
        assertProblemDetail(nulReasonResp, 400, "INVALID_REQUEST", nulReasonCorr);

        // CRLF in reason -> 200, logs include correlation_id and contain zero raw CR/LF
        Logger serviceLogger = (Logger) LoggerFactory.getLogger(AdminOutboxReplayService.class);
        Logger outboxLogger = (Logger) LoggerFactory.getLogger(OutboxReplayService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        serviceLogger.addAppender(appender);
        outboxLogger.addAppender(appender);
        try {
            String crlfCorr = "corr-crlf-reason-" + UUID.randomUUID();
            HttpResponse<String> crlfResp = post(
                    "/api/v1/admin/outbox/" + failedEventId + "/replay",
                    adminToken,
                    "{\"reason\":\"line1\\r\\nFORGED_LOG=true\"}",
                    crlfCorr
            );
            assertThat(crlfResp.statusCode()).isEqualTo(200);

            List<String> messages = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .toList();
            assertThat(messages).anySatisfy(msg ->
                    assertThat(msg).contains("correlation_id=" + crlfCorr)
            );
            assertThat(messages).allSatisfy(msg ->
                    assertThat(msg).doesNotContain("\r").doesNotContain("\n")
            );
        } finally {
            serviceLogger.detachAppender(appender);
            outboxLogger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void firewallRejectedPathReturnsUnified400InvalidRequestProblemDetail() throws Exception {
        String corrId = "corr-firewall-400-" + UUID.randomUUID();
        HttpResponse<String> response = get("/api/v1/admin/audit-logs;jsessionid=1", null, corrId);
        assertThat(response.statusCode()).isEqualTo(400);
        assertProblemDetail(response, 400, "INVALID_REQUEST", corrId);
        assertThat(response.body()).doesNotContain("<html", "jsessionid");
    }

    @Test
    void malformedPercentEncodingInQueryReturns400InsteadOf500() throws Exception {
        String adminToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-admin-encoding", List.of("ADMIN"), clock.instant().plusSeconds(300));
        List<String> paths = List.of(
                "/api/v1/admin/outbox/events?status=%zz",
                "/api/v1/admin/outbox/events?status=FAILED&cursor=%zz",
                "/api/v1/admin/audit-logs?actorId=%zz",
                "/actuator/health?unknown=%zz"
        );
        for (String path : paths) {
            String corrId = "corr-bad-encoding-" + UUID.randomUUID();
            RawHttp.Response response = RawHttp.get(port, path, Map.of(
                    "Authorization", "Bearer " + adminToken,
                    "X-Correlation-Id", corrId
            ));
            assertThat(response.status()).as(path).isEqualTo(400);
            assertProblemDetail(response.contentType(), response.body(), 400, "INVALID_REQUEST", corrId);
        }
    }

    @Test
    void multipartBodiesAreNeverParsed() throws Exception {
        // If it were parsed, the malformed size would be refused.
        HttpResponse<String> response = sendMultipart(
                "GET", "/api/v1/search/products?keyword=x", null, "multipart/form-data; boundary=B", formField("size", "x"));
        assertThat(response.statusCode()).isEqualTo(200);

        String adminToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-admin-parts", List.of("ADMIN"), clock.instant().plusSeconds(300));
        response = sendMultipart("GET", "/api/v1/admin/test-parameter?query=1", adminToken, "multipart/form-data; boundary=B", formField("body", "1"));
        assertThat(response.body()).isEqualTo("query=1 body=null");
    }

    @Test
    void malformedMultipartNeverCausesAServerError() throws Exception {
        String part = formField("f", "abc").replace("name=\"f\"", "name=\"f\"; filename=\"f\"");
        Map<String, List<String>> requests = Map.of(
                "no boundary", List.of("multipart/form-data", ""),
                "boundary too long", List.of("multipart/form-data; boundary=" + "B".repeat(7000), "x"),
                "truncated", List.of("multipart/form-data; boundary=B", part.substring(0, part.length() - 8)),
                "file too large", List.of("multipart/form-data; boundary=B", part.replace("abc", "a".repeat(1_100_000))),
                "too many parts", List.of("multipart/form-data; boundary=B", part.replace("--B--\r\n", "").repeat(200) + "--B--\r\n"),
                "unclosed file name quote", List.of("multipart/form-data; boundary=B",
                        "--B\r\nContent-Disposition: form-data; name=\"size\"; filename=\"\r\n\r\nx\r\n--B--\r\n"),
                "nested multipart without boundary", List.of("multipart/form-data; boundary=B",
                        "--B\r\nContent-Disposition: form-data; name=\"size\"\r\nContent-Type: multipart/mixed\r\n\r\nx\r\n--B--\r\n")
        );
        assertNoServerErrors(requests);
    }

    @Test
    void randomlyDamagedMultipartNeverCausesAServerError() throws Exception {
        String body = "--B\r\nContent-Disposition: form-data; name=\"size\"; filename=\"f.txt\"\r\nContent-Type: text/plain; charset=utf-8\r\n\r\n1\r\n"
                + "--B\r\nContent-Disposition: form-data; name=\"m\"\r\nContent-Type: multipart/mixed; boundary=C\r\n\r\n"
                + "--C\r\nContent-Disposition: attachment; filename*=utf-8''%41\r\nContent-Transfer-Encoding: base64\r\n\r\nQQ==\r\n--C--\r\n--B--\r\n";
        String[] fragments = {"\"", "\r\n", "\r", "\n", "--B", "--C", "--", ";", "=", "%zz", "\u0000", "\u00ff", ":", " ", "=?utf-8?B?!?=", "boundary=", ""};
        Random random = new Random(20261228);
        Map<String, List<String>> requests = new LinkedHashMap<>();
        for (int i = 0; i < 300; i++) {
            StringBuilder damaged = new StringBuilder(body);
            for (int edits = 1 + random.nextInt(4); edits > 0; edits--) {
                int start = random.nextInt(damaged.length() + 1);
                int end = Math.min(damaged.length(), start + random.nextInt(random.nextInt(10) == 0 ? 200 : 12));
                damaged.replace(start, end, fragments[random.nextInt(fragments.length)]);
            }
            requests.put("#" + i + " " + damaged, List.of("multipart/form-data; boundary=B", damaged.toString()));
        }
        assertNoServerErrors(requests);
    }

    /** Sends each request (content type and body) to public and admin endpoints alike. */
    private void assertNoServerErrors(Map<String, List<String>> requests) throws Exception {
        String adminToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-admin-multipart", List.of("ADMIN"), clock.instant().plusSeconds(300));
        Logger rootLogger = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        rootLogger.addAppender(appender);
        try {
            SoftAssertions softly = new SoftAssertions();
            for (Map.Entry<String, List<String>> request : requests.entrySet()) {
                for (String path : List.of("/actuator/health", "/api/v1/products/categories", "/api/v1/search/products",
                        "/api/v1/admin/audit-logs", "/api/v1/admin/outbox/events?status=FAILED")) {
                    HttpResponse<String> response = sendMultipart("GET", path, path.contains("/admin/") ? adminToken : null,
                            request.getValue().getFirst(), request.getValue().getLast());
                    softly.assertThat(response.statusCode()).as("%s: %s", path, request.getKey()).isEqualTo(200);
                }
                HttpResponse<String> response = sendMultipart("POST", "/api/v1/admin/outbox/" + UUID.randomUUID() + "/replay",
                        adminToken, request.getValue().getFirst(), request.getValue().getLast());
                softly.assertThat(response.statusCode()).as("replay: %s", request.getKey()).isEqualTo(415);
            }
            softly.assertAll();
            // Redis clients of test contexts that are already closed may still log this in the background.
            assertThat(appender.list)
                    .filteredOn(event -> !event.getLoggerName()
                            .equals("io.netty.util.concurrent.DefaultPromise.rejectedExecution"))
                    .noneMatch(event -> event.getLevel().isGreaterOrEqual(Level.ERROR));
        } finally {
            rootLogger.detachAppender(appender);
            appender.stop();
        }
    }

    private static String formField(String name, String value) {
        return "--B\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n--B--\r\n";
    }

    private HttpResponse<String> sendMultipart(
            String method, String path, String bearerToken, String contentType, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", contentType)
                .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.ISO_8859_1));
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void nulInQueryParametersReturns400() throws Exception {
        String admin = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-nul", List.of("ADMIN"), clock.instant().plusSeconds(300));
        for (String query : List.of(
                "audit-logs?actorId=%00", "audit-logs?resourceType=a%00", "audit-logs?resourceId=%00b",
                "audit-logs?cursor=%00", "outbox/events?status=%00", "outbox/events?status=FAILED&cursor=%00"
        )) {
            String corrId = "corr-nul-query-" + UUID.randomUUID();
            HttpResponse<String> response = get("/api/v1/admin/" + query, admin, corrId);
            assertThat(response.statusCode()).as(query).isEqualTo(400);
            assertProblemDetail(response, 400, "INVALID_REQUEST", corrId);
        }
    }

    @Test
    void headIsPublicWhereGetIsButOptionsIsNot() throws Exception {
        for (String path : List.of("/actuator/health", "/api/v1/products/categories", "/api/v1/search/products",
                "/api/v1/inventory/availability?skuIds=sku_unknown")) {
            RawHttp.Response get = RawHttp.get(port, path, Map.of());
            RawHttp.Response head = RawHttp.send(port, "HEAD", path, Map.of(), "");
            assertThat(head.status()).as(path).isEqualTo(200);
            assertThat(head.contentType()).isEqualTo(get.contentType());
            assertThat(head.body()).isEmpty();
            assertThat(RawHttp.send(port, "OPTIONS", path, Map.of(), "").status()).as(path).isEqualTo(401);
        }
        assertThat(RawHttp.send(port, "HEAD", "/api/v1/products/none", Map.of(), "").status()).isEqualTo(404);
        assertThat(RawHttp.send(port, "HEAD", "/api/v1/products/categories",
                Map.of("Authorization", "Bearer not-a-token"), "").status()).isEqualTo(401);
        for (String path : List.of("/api/v1/me", "/api/v1/buyers/anyone/profile", "/api/v1/inventory/unknown",
                "/api/v1/admin/me", "/api/v1/admin/audit-logs", "/api/v1/admin/outbox/events", "/error", "/actuator/info")) {
            assertThat(RawHttp.send(port, "HEAD", path, Map.of(), "").status()).as(path).isEqualTo(401);
        }
    }

    @Test
    void anonymousHealthProbeWithHostileHeadersNeverFailsOrLogsAnError() throws Exception {
        Logger rootLogger = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        rootLogger.addAppender(appender);
        try {
            for (String header : List.of("Accept", "Accept-Charset", "Accept-Encoding", "Accept-Language",
                    "Authorization", "Cache-Control", "Content-Type", "Cookie", "Forwarded", "If-Modified-Since",
                    "If-None-Match", "Origin", "Range", "User-Agent", "X-Correlation-Id", "X-Forwarded-For",
                    "X-Forwarded-Host", "traceparent", "baggage")) {
                for (String value : List.of("secret\u0085value", "secret\u0000value", "secret\u007fvalue")) {
                    for (String method : List.of("GET", "HEAD")) {
                        RawHttp.Response response = RawHttp.send(
                                port, method, "/actuator/health", Map.of(header, value), "");
                        assertThat(response.status()).as("%s %s", method, header).isIn(200, 400, 401);
                        assertThat(response.head() + response.body()).as(header).doesNotContain("secret");
                    }
                }
            }
            assertThat(appender.list).noneMatch(event -> event.getLevel().isGreaterOrEqual(Level.ERROR));
        } finally {
            rootLogger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void nulInPublicQueriesIsAClientError() throws Exception {
        for (String target : List.of(
                "/api/v1/inventory/availability?skuIds=%00", "/api/v1/inventory/availability?skuIds=a,%00",
                "/api/v1/search/products?keyword=%00", "/api/v1/search/products?categoryId=%00",
                "/api/v1/search/products?brand=%00",
                "/api/v1/search/products?cursor=%00")) {
            RawHttp.Response response = RawHttp.get(port, target, Map.of());
            assertThat(response.status()).as(target).isEqualTo(400);
        }
        // Converting an enum trims the value to nothing, so this is the same as no sort at all.
        assertThat(RawHttp.get(port, "/api/v1/search/products?sort=%00", Map.of()).status()).isEqualTo(200);
    }

    @Test
    void unreadableRequestBodyReturns400WithoutFakeDeniedAudit() throws Exception {
        String adminToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-admin-body", List.of("ADMIN"), clock.instant().plusSeconds(300));
        String path = "/api/v1/admin/outbox/" + UUID.randomUUID() + "/replay";
        Map<String, List<String>> bodies = Map.of(
                "bad chunk", List.of("Transfer-Encoding", "chunked", "ZZ\r\n"),
                "chunk cut short", List.of("Transfer-Encoding", "chunked", "5\r\n{\"r"),
                "shorter than announced", List.of("Content-Length", "100", "{\"re")
        );
        for (Map.Entry<String, List<String>> body : bodies.entrySet()) {
            String corrId = "corr-unreadable-" + UUID.randomUUID();
            RawHttp.Response response = RawHttp.send(port, "POST", path, Map.of(
                    "Authorization", "Bearer " + adminToken,
                    "X-Correlation-Id", corrId,
                    "Content-Type", "application/json",
                    body.getValue().get(0), body.getValue().get(1)
            ), body.getValue().get(2));
            assertThat(response.status()).as(body.getKey()).isEqualTo(400);
            assertProblemDetail(response.contentType(), response.body(), 400, "INVALID_REQUEST", corrId);
            assertThat(response.header("X-Correlation-Id")).hasValue(corrId);
            assertNoAuditLogForCorrelation(corrId);
        }
    }

    @Test
    void formBodiesAreNeverParsedOutsidePost() throws Exception {
        String adminToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-admin-form", List.of("ADMIN"), clock.instant().plusSeconds(300));
        for (String method : List.of("PUT", "PATCH", "DELETE")) {
            String corrId = "corr-form-" + UUID.randomUUID();
            RawHttp.Response response = RawHttp.send(port, method, "/api/v1/admin/audit-logs", Map.of(
                    "Authorization", "Bearer " + adminToken,
                    "X-Correlation-Id", corrId,
                    "Content-Type", "application/x-www-form-urlencoded",
                    "Content-Length", "5"
            ), "x=%zz");
            assertThat(response.status()).as(method).isEqualTo(405);
            assertProblemDetail(response.contentType(), response.body(), 405, "METHOD_NOT_ALLOWED", corrId);
        }
    }

    @Test
    void requestsRefusedByTheContainerReturnProblemDetail() throws Exception {
        assertContainerError("GET", "/api/v1/products/%zz", Map.of(), 400, "INVALID_REQUEST");
        assertContainerError("GET", "/api/v1/products/%00", Map.of(), 400, "INVALID_REQUEST");
        assertContainerError("GET", "/api/v1/products/a%2Fb", Map.of(), 400, "INVALID_REQUEST");
        assertContainerError("GET", "/api/v1/products/{id}", Map.of(), 400, "INVALID_REQUEST");
        assertContainerError("GET", "/api/v1/products", Map.of("Content-Length", "abc"), 400, "INVALID_REQUEST");
        assertContainerError("GET", "/api/v1/products", Map.of("X-Large", "a".repeat(20_000)), 400, "INVALID_REQUEST");
        assertContainerError("GET", "/api/v1/products", Map.of("Expect", "something"), 417, "EXPECTATION_FAILED");
        assertContainerError("GET", "/api/v1/products", Map.of("Transfer-Encoding", "unknown"), 501, "NOT_IMPLEMENTED");
        assertContainerError("GET", "/api/v1/products?" + "a".repeat(9_000), Map.of(), 414, "URI_TOO_LONG");
    }

    private void assertContainerError(
            String method, String target, Map<String, String> headers, int expectedStatus, String expectedCode) throws Exception {
        RawHttp.Response response = RawHttp.send(port, method, target, headers, "");
        String description = target.substring(0, Math.min(40, target.length())) + " " + headers.keySet();
        assertThat(response.status()).as(description).isEqualTo(expectedStatus);
        assertThat(response.header("X-Correlation-Id")).as(description).isPresent();
        assertProblemDetail(response.contentType(), response.body(), expectedStatus, expectedCode,
                response.header("X-Correlation-Id").orElseThrow());
    }

    @Test
    void containerErrorsKeepOnlyValidCorrelationIds() throws Exception {
        assertThat(RawHttp.get(port, "/%zz", Map.of("X-Correlation-Id", "corr-container")).header("X-Correlation-Id"))
                .hasValue("corr-container");
        RawHttp.Response replaced = RawHttp.get(port, "/%zz", Map.of("X-Correlation-Id", "\"<b>"));
        assertThat(replaced.header("X-Correlation-Id").orElseThrow()).startsWith("req_");
        assertThat(replaced.body()).doesNotContain("<b>");
    }

    @Test
    void requestsTheFirewallRejectsLateReturn400WithoutErrorLogOrAudit() throws Exception {
        Logger rootLogger = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        rootLogger.addAppender(appender);
        try {
            for (String method : List.of("GET", "HEAD")) {
                for (String name : List.of("a%0a", "a%0d", "a%00", "a%7f", "a%C2%85")) {
                    assertRejected(method, "/actuator/health?" + name + "=1", Map.of(), "");
                }
                assertRejected(method, "/actuator/health", Map.of("Content-Type", "text/plain\u0085"), "");
                assertRejected(method, "/api/v1/products/none/unregistered", Map.of("Accept-Encoding", "gzip\u0085"), "");
            }

            String authorization = "Bearer " + signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-admin-firewall", List.of("ADMIN"), clock.instant().plusSeconds(300));
            String replay = "/api/v1/admin/outbox/" + UUID.randomUUID() + "/replay";
            String form = "application/x-www-form-urlencoded";
            for (String name : List.of("a%0a", "a%00")) {
                assertRejected("POST", replay,
                        Map.of("Authorization", authorization, "Content-Type", form, "Content-Length", "6"), name + "=1");
            }
            assertRejected("POST", replay,
                    Map.of("Authorization", authorization, "Content-Type", "application/json\u0085", "Content-Length", "2"), "{}");
            assertRejected("GET", "/api/v1/admin/does-not-exist",
                    Map.of("Authorization", authorization, "Accept-Encoding", "gzip\u0085"), "");
            assertThat(appender.list).noneMatch(event -> event.getLevel().isGreaterOrEqual(Level.ERROR));
        } finally {
            rootLogger.detachAppender(appender);
            appender.stop();
        }
    }

    private void assertRejected(String method, String target, Map<String, String> headers, String body) throws Exception {
        String corrId = "corr-rejected-" + UUID.randomUUID();
        Map<String, String> allHeaders = new LinkedHashMap<>(headers);
        allHeaders.put("X-Correlation-Id", corrId);
        RawHttp.Response response = RawHttp.send(port, method, target, allHeaders, body);
        assertThat(response.status()).as("%s %s %s", method, target, headers.keySet()).isEqualTo(400);
        if (method.equals("HEAD")) {
            assertThat(response.contentType()).startsWith("application/problem+json");
            assertThat(response.body()).isEmpty();
        } else {
            assertProblemDetail(response.contentType(), response.body(), 400, "INVALID_REQUEST", corrId);
        }
        assertNoAuditLogForCorrelation(corrId);
    }

    @Test
    void otherIllegalStateExceptionsStillReturn500() throws Exception {
        String adminToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-admin-state", List.of("ADMIN"), clock.instant().plusSeconds(300));
        String corrId = "corr-illegal-state-" + UUID.randomUUID();
        HttpResponse<String> response = get("/api/v1/admin/test-illegal-state", adminToken, corrId);
        assertThat(response.statusCode()).isEqualTo(500);
        assertProblemDetail(response, 500, "INTERNAL_ERROR", corrId);
    }

    @Test
    void recordSuccessFailureIncrementsMetricAndRollsBackOuterReplayTransaction() {
        UUID failedEventId = insertOutboxEvent(OutboxStatus.FAILED);
        AuditLogRepository failingRepo = Mockito.mock(AuditLogRepository.class);
        Mockito.doThrow(new DataAccessResourceFailureException("Simulated audit DB outage"))
                .when(failingRepo).insert(Mockito.any(), Mockito.any());

        DefaultAuditLogWriter failingAuditWriter = new DefaultAuditLogWriter(failingRepo, objectMapper, clock, meterRegistry);
        AdminOutboxReplayService failingReplayService = new AdminOutboxReplayService(outboxReplayService, failingAuditWriter);

        double before = meterRegistry.counter(MercatoAccessDeniedHandler.AUDIT_WRITE_FAILED_METRIC).count();
        AuthenticatedActor actor = new AuthenticatedActor(
                "staff-admin-fail",
                ActorRealm.STAFF,
                Set.of(MercatoRole.ADMIN),
                Set.of(),
                "corr-record-success-fail-" + UUID.randomUUID(),
                null
        );

        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> txTemplate.executeWithoutResult(status ->
                failingReplayService.replayFailedEvent(failedEventId, actor, "should rollback")
        )).isInstanceOf(DataAccessResourceFailureException.class);

        double after = meterRegistry.counter(MercatoAccessDeniedHandler.AUDIT_WRITE_FAILED_METRIC).count();
        assertThat(after).isEqualTo(before + 1.0);

        String eventStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM mercato_outbox.outbox_events WHERE event_id = ?",
                String.class,
                failedEventId
        );
        assertThat(eventStatus).isEqualTo("FAILED");
    }

    @Test
    void auditLogWriterDualTransactionSemanticsRollbackSuccessAndPersistDenied() {
        AuditLogEntry sampleEntry = AuditLogEntry.builder()
                .actorId("staff-tx-test")
                .actorRole("ADMIN")
                .actorRealm("mercato-staff")
                .action("TX_TEST")
                .resourceType("outbox_event")
                .resourceId("evt-tx-mandatory")
                .correlationId("corr-tx-mandatory-" + UUID.randomUUID())
                .build();

        // 1. recordSuccess outside a transaction must fail loudly (Propagation.MANDATORY)
        assertThatThrownBy(() -> auditLogWriter.recordSuccess(sampleEntry))
                .isInstanceOf(IllegalTransactionStateException.class);

        // 2. When outer transaction rolls back after replay + recordSuccess, BOTH roll back atomically
        UUID failedEventId = insertOutboxEvent(OutboxStatus.FAILED);
        String rollbackCorr = "corr-tx-rollback-" + UUID.randomUUID();
        AuthenticatedActor actor = new AuthenticatedActor(
                "staff-rollback",
                ActorRealm.STAFF,
                Set.of(MercatoRole.ADMIN),
                Set.of(),
                rollbackCorr,
                null
        );

        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> txTemplate.executeWithoutResult(status -> {
            adminOutboxReplayService.replayFailedEvent(failedEventId, actor, "simulated crash");
            throw new IllegalStateException("Simulated failure before commit");
        })).isInstanceOf(IllegalStateException.class);

        String eventStatusAfterRollback = jdbcTemplate.queryForObject(
                "SELECT status FROM mercato_outbox.outbox_events WHERE event_id = ?",
                String.class,
                failedEventId
        );
        assertThat(eventStatusAfterRollback).isEqualTo("FAILED");

        assertNoAuditLogForCorrelation(rollbackCorr);

        // 3. recordDenied uses REQUIRES_NEW and survives outer transaction rollback
        String deniedCorr = "corr-tx-denied-survives-" + UUID.randomUUID();
        assertThatThrownBy(() -> txTemplate.executeWithoutResult(status -> {
            auditLogWriter.recordDenied(AuditLogEntry.builder()
                    .actorId("staff-rollback")
                    .actorRole("ADMIN")
                    .actorRealm("mercato-staff")
                    .action("TX_DENIED_TEST")
                    .resourceType("outbox_event")
                    .resourceId(failedEventId.toString())
                    .reason("rejected in rolled-back tx")
                    .correlationId(deniedCorr)
                    .build());
            throw new IllegalStateException("Outer transaction rolled back");
        })).isInstanceOf(IllegalStateException.class);

        Integer deniedAuditCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mercato_iam.audit_logs WHERE correlation_id = ? AND outcome = 'DENIED'",
                Integer.class,
                deniedCorr
        );
        assertThat(deniedAuditCount).isEqualTo(1);
    }

    @Test
    void postgresAppendOnlyTriggersBlockUpdateDeleteAndTruncateOnAuditLogs() {
        AuditLogRecord inserted = auditLogWriter.recordDenied(AuditLogEntry.builder()
                .actorId("staff-immutability")
                .actorRole("ADMIN")
                .actorRealm("mercato-staff")
                .action("IMMUTABILITY_CHECK")
                .resourceType("audit_log")
                .resourceId("self")
                .correlationId("corr-immutable-" + UUID.randomUUID())
                .build());

        assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE mercato_iam.audit_logs SET reason = 'tampered' WHERE audit_id = ?",
                inserted.auditId()
        ))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");

        assertThatThrownBy(() -> jdbcTemplate.update(
                "DELETE FROM mercato_iam.audit_logs WHERE audit_id = ?",
                inserted.auditId()
        ))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");

        // The audit_client_info foreign key blocks a plain TRUNCATE before the trigger can run.
        assertThatThrownBy(() -> jdbcTemplate.execute("TRUNCATE TABLE mercato_iam.audit_logs"))
                .hasMessageContaining("cannot truncate a table referenced in a foreign key constraint");
        assertThatThrownBy(() -> jdbcTemplate.execute("TRUNCATE TABLE mercato_iam.audit_logs CASCADE"))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");
    }

    @Test
    void jooqAndJdbcClientShareOneSpringTransaction() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        String countSql = "SELECT count(*) FROM mercato_iam.sellers WHERE seller_id IN ('sel_jooq', 'sel_jdbc')";

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            dsl.insertInto(SELLERS)
                    .set(SELLERS.SELLER_ID, "sel_jooq")
                    .set(SELLERS.NAME, "jOOQ")
                    .set(SELLERS.TYPE, "THIRD_PARTY")
                    .set(SELLERS.STATUS, "ACTIVE")
                    .set(SELLERS.CREATED_AT, now)
                    .set(SELLERS.UPDATED_AT, now)
                    .execute();
            jdbcClient.sql("""
                    INSERT INTO mercato_iam.sellers (seller_id, name, type, status, created_at, updated_at)
                    SELECT 'sel_jdbc', name, type, status, created_at, updated_at
                      FROM mercato_iam.sellers WHERE seller_id = 'sel_jooq'
                    """).update();

            assertThat(dsl.fetchCount(SELLERS, SELLERS.SELLER_ID.in("sel_jooq", "sel_jdbc"))).isEqualTo(2);
            assertThat(jdbcClient.sql(countSql).query(Integer.class).single()).isEqualTo(2);
            status.setRollbackOnly();
        });

        assertThat(jdbcClient.sql(countSql).query(Integer.class).single()).isZero();
    }

    @Test
    void tokenHygieneRejectsWrongIssuerWrongAudienceExpiredTokenAndTamperedSignatureWith401AndZeroAuditRows() throws Exception {
        String wrongIssuerToken = signToken(
                UNTRUSTED_KEY_PAIR,
                "https://evil.example.invalid/realms/mercato-staff",
                STAFF_AUDIENCE,
                "evil-admin",
                List.of("ADMIN"),
                clock.instant().plusSeconds(300)
        );
        String wrongIssCorr = "corr-wrong-iss-" + UUID.randomUUID();
        HttpResponse<String> wrongIssResp = get("/api/v1/admin/audit-logs", wrongIssuerToken, wrongIssCorr);
        assertThat(wrongIssResp.statusCode()).isEqualTo(401);
        assertProblemDetail(wrongIssResp, 401, "UNAUTHENTICATED", wrongIssCorr);
        assertNoAuditLogForCorrelation(wrongIssCorr);

        String wrongAudToken = signToken(
                STAFF_KEY_PAIR,
                STAFF_ISSUER,
                "wrong-audience",
                "staff-wrong-aud",
                List.of("ADMIN"),
                clock.instant().plusSeconds(300)
        );
        String wrongAudCorr = "corr-wrong-aud-" + UUID.randomUUID();
        HttpResponse<String> wrongAudResp = get("/api/v1/admin/audit-logs", wrongAudToken, wrongAudCorr);
        assertThat(wrongAudResp.statusCode()).isEqualTo(401);
        assertProblemDetail(wrongAudResp, 401, "UNAUTHENTICATED", wrongAudCorr);
        assertNoAuditLogForCorrelation(wrongAudCorr);

        String expiredToken = signToken(
                STAFF_KEY_PAIR,
                STAFF_ISSUER,
                STAFF_AUDIENCE,
                "expired-admin",
                List.of("ADMIN"),
                clock.instant().minusSeconds(120)
        );
        String expiredCorr = "corr-expired-" + UUID.randomUUID();
        HttpResponse<String> expiredResp = get("/api/v1/admin/audit-logs", expiredToken, expiredCorr);
        assertThat(expiredResp.statusCode()).isEqualTo(401);
        assertProblemDetail(expiredResp, 401, "UNAUTHENTICATED", expiredCorr);
        assertNoAuditLogForCorrelation(expiredCorr);

        // Signed with wrong private key for trusted issuer -> tampered signature
        String wrongKeyToken = signToken(
                UNTRUSTED_KEY_PAIR,
                STAFF_ISSUER,
                STAFF_AUDIENCE,
                "tampered-admin",
                List.of("ADMIN"),
                clock.instant().plusSeconds(300)
        );
        String tamperedCorr = "corr-tampered-" + UUID.randomUUID();
        HttpResponse<String> tamperedResp = get("/api/v1/admin/audit-logs", wrongKeyToken, tamperedCorr);
        assertThat(tamperedResp.statusCode()).isEqualTo(401);
        assertProblemDetail(tamperedResp, 401, "UNAUTHENTICATED", tamperedCorr);
        assertNoAuditLogForCorrelation(tamperedCorr);
    }

    private void assertProblemDetail(
            HttpResponse<String> response,
            int expectedStatus,
            String expectedCode,
            String expectedCorrelationId
    ) throws Exception {
        assertProblemDetail(
                response.headers().firstValue("Content-Type").orElse(""),
                response.body(),
                expectedStatus,
                expectedCode,
                expectedCorrelationId
        );
    }

    private void assertProblemDetail(
            String contentType,
            String responseBody,
            int expectedStatus,
            String expectedCode,
            String expectedCorrelationId
    ) throws Exception {
        assertThat(contentType).startsWith("application/problem+json");
        JsonNode body = objectMapper.readTree(responseBody);
        assertThat(body.get("status").asInt()).isEqualTo(expectedStatus);
        assertThat(body.get("type").asText()).startsWith("https://mercato.dev/problems/");
        assertThat(body.get("title").asText()).isNotBlank();
        assertThat(body.get("detail").asText()).isNotBlank();
        assertThat(body.get("code").asText()).isEqualTo(expectedCode);
        assertThat(body.get("correlationId").asText()).isEqualTo(expectedCorrelationId);
        assertThat(body.has("details")).isTrue();
        assertThat(responseBody).doesNotContain("Exception", "java.");
    }

    private void assertNoAuditLogForCorrelation(String correlationId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mercato_iam.audit_logs WHERE correlation_id = ?",
                Integer.class,
                correlationId
        );
        assertThat(count).as("Expected zero audit_logs rows for correlationId=%s", correlationId).isZero();
    }

    private void assertDeniedAuditRecorded(
            String correlationId,
            String expectedActorId,
            String expectedRole,
            String expectedRealm,
            String expectedResourceId
    ) {
        Map<String, Object> row = jdbcTemplate.queryForMap(
                """
                SELECT actor_id, actor_role, actor_realm, outcome, resource_id, metadata::text AS metadata
                FROM mercato_iam.audit_logs
                WHERE correlation_id = ?
                """,
                correlationId
        );
        assertThat(row.get("actor_id")).isEqualTo(expectedActorId);
        assertThat(row.get("actor_role")).isEqualTo(expectedRole);
        assertThat(row.get("actor_realm")).isEqualTo(expectedRealm);
        assertThat(row.get("outcome")).isEqualTo(AuditOutcome.DENIED.name());
        assertThat(row.get("resource_id")).isEqualTo(expectedResourceId);
        assertThat(row.get("metadata").toString()).doesNotContain("Bearer", "eyJ");
    }

    private UUID insertOutboxEvent(OutboxStatus targetStatus) {
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        UuidV7Generator uuidGenerator = new UuidV7Generator(clock);
        UUID eventId = txTemplate.execute(status -> {
            String aggregateId = "ord_" + UUID.randomUUID();
            EventEnvelope<Map<String, Object>> envelope = EventEnvelope.<Map<String, Object>>builder()
                    .eventId(uuidGenerator.generate())
                    .eventType("mercato.order.created")
                    .source("mercato/ordering")
                    .occurredAt(clock.instant())
                    .aggregateType("order")
                    .aggregateId(aggregateId)
                    .aggregateVersion(1L)
                    .partitionKey(aggregateId)
                    .idempotencyKey(aggregateId + ":v1:created")
                    .correlationId("corr-" + aggregateId)
                    .data(Map.of("orderId", aggregateId))
                    .build();
            OutboxEvent written = outboxWriter.write(EventTopics.ORDER_EVENTS_V1, envelope);
            if (targetStatus == OutboxStatus.FAILED) {
                jdbcTemplate.update(
                        "UPDATE mercato_outbox.outbox_events SET status = 'FAILED', retry_count = 5, last_error = 'simulated failure' WHERE event_id = ?",
                        written.eventId()
                );
            }
            return written.eventId();
        });
        assertThat(eventId).isNotNull();
        return eventId;
    }

    private HttpResponse<String> get(String path, String bearerToken, String correlationId) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .header("X-Correlation-Id", correlationId)
                .GET();
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String bearerToken, String jsonBody, String correlationId) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .header("X-Correlation-Id", correlationId)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody));
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String signToken(
            KeyPair keyPair,
            String issuer,
            String audience,
            String subject,
            List<String> realmRoles,
            Instant expiresAt
    ) throws JOSEException {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .audience(audience)
                .subject(subject)
                .issueTime(Date.from(expiresAt.minusSeconds(600)))
                .expirationTime(Date.from(expiresAt))
                .claim("realm_access", Map.of("roles", realmRoles))
                .build();
        SignedJWT signedJwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims);
        signedJwt.sign(new RSASSASigner((RSAPrivateKey) keyPair.getPrivate()));
        return signedJwt.serialize();
    }

    private static KeyPair generateRsaKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to generate ephemeral RSA key pair", ex);
        }
    }
}
