package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import io.github.joe830507.mercato.iam.internal.outbox.AdminOutboxReplayService;
import io.github.joe830507.mercato.iam.internal.security.IamSecurityConfiguration;
import io.github.joe830507.mercato.iam.internal.security.MercatoAuthenticationEntryPoint;
import io.github.joe830507.mercato.iam.internal.security.MercatoJwtDecoderRegistry;
import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.github.joe830507.mercato.libs.outbox.OutboxEvent;
import io.github.joe830507.mercato.libs.outbox.OutboxStatus;
import io.github.joe830507.mercato.libs.outbox.OutboxWriter;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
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
                    BUYER_ISSUER, buyerDecoder,
                    STAFF_ISSUER, staffDecoder
            );
            return issuer -> Optional.ofNullable(decoders.get(issuer));
        }
    }

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private Clock clock;

    @Autowired
    private OutboxWriter outboxWriter;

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
            assertProblemDetail(response, 401, "UNAUTHORIZED", corrId);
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
        assertProblemDetail(replayResponse, 401, "UNAUTHORIZED", replayCorr);
        assertNoAuditLogForCorrelation(replayCorr);

        double failuresAfter = meterRegistry.counter(MercatoAuthenticationEntryPoint.AUTH_FAILURE_METRIC).count();
        assertThat(failuresAfter).isGreaterThanOrEqualTo(failuresBefore + 6.0);
    }

    @Test
    void buyerCanAccessOwnResourcesAndGets404ForOtherBuyerAnd403WithDeniedAuditForAdmin() throws Exception {
        String buyerToken = signToken(BUYER_KEY_PAIR, BUYER_ISSUER, BUYER_AUDIENCE, "buyer-100", List.of("BUYER"), clock.instant().plusSeconds(300));

        HttpResponse<String> meResp = get("/api/v1/me", buyerToken, "corr-buyer-me");
        assertThat(meResp.statusCode()).isEqualTo(200);
        JsonNode meJson = objectMapper.readTree(meResp.body());
        assertThat(meJson.get("subjectId").asText()).isEqualTo("buyer-100");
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
        assertDeniedAuditRecorded(buyerRouteCorr, "staff-admin-1", "ADMIN", "mercato-staff", "GET /api/v1/me");

        String unknownRouteCorr = "corr-default-deny-" + UUID.randomUUID();
        HttpResponse<String> unknownResp = get("/api/unknown/route", adminToken, unknownRouteCorr);
        assertThat(unknownResp.statusCode()).isEqualTo(403);
        assertProblemDetail(unknownResp, 403, "FORBIDDEN", unknownRouteCorr);
        assertDeniedAuditRecorded(unknownRouteCorr, "staff-admin-1", "ADMIN", "mercato-staff", "GET /api/unknown/route");
    }

    @Test
    void staffOperatorCanQueryFailedOutboxAndAuditLogsButCannotReplayOutboxEvents() throws Exception {
        String operatorToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-op-1", List.of("OPERATOR"), clock.instant().plusSeconds(300));
        UUID failedEventId = insertOutboxEvent(OutboxStatus.FAILED);

        HttpResponse<String> auditListResp = get("/api/v1/admin/audit-logs?limit=5", operatorToken, "corr-op-audit-read");
        assertThat(auditListResp.statusCode()).isEqualTo(200);

        HttpResponse<String> failedEventsResp = get("/api/v1/admin/outbox/events?status=FAILED&limit=50", operatorToken, "corr-op-outbox-list");
        assertThat(failedEventsResp.statusCode()).isEqualTo(200);
        assertThat(failedEventsResp.body()).contains(failedEventId.toString());

        String denyCorr = "corr-op-replay-deny-" + UUID.randomUUID();
        HttpResponse<String> replayResp = post(
                "/api/v1/admin/outbox/" + failedEventId + "/replay",
                operatorToken,
                "{\"reason\":\"operator tried replay\"}",
                denyCorr
        );
        assertThat(replayResp.statusCode()).isEqualTo(403);
        assertProblemDetail(replayResp, 403, "FORBIDDEN", denyCorr);
        assertDeniedAuditRecorded(denyCorr, "staff-op-1", "OPERATOR", "mercato-staff", "POST /api/v1/admin/outbox/" + failedEventId + "/replay");

        String currentStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM mercato_outbox.outbox_events WHERE event_id = ?",
                String.class,
                failedEventId
        );
        assertThat(currentStatus).isEqualTo("FAILED");
    }

    @Test
    void staffAdminCanQueryFailedEventsAndReplayAtomicallyWithSuccessAuditLog() throws Exception {
        UUID eventId = insertOutboxEvent(OutboxStatus.FAILED);
        String adminToken = signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, "staff-admin-replay", List.of("ADMIN"), clock.instant().plusSeconds(300));

        HttpResponse<String> listResp = get("/api/v1/admin/outbox/events?status=FAILED&limit=50", adminToken, "corr-admin-outbox-list");
        assertThat(listResp.statusCode()).isEqualTo(200);
        assertThat(listResp.body()).contains(eventId.toString());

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
        assertThat(auditRow.get("actor_role")).isEqualTo("ADMIN");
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
    void staffAdminReplayReturns409And404ProblemDetailWithDeniedAuditRows() throws Exception {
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
        assertProblemDetail(conflictResp, 409, "OUTBOX_REPLAY_NOT_ALLOWED", conflictCorr);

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
        assertProblemDetail(missingResp, 404, "OUTBOX_EVENT_NOT_FOUND", missingCorr);

        List<Map<String, Object>> missingAudits = jdbcTemplate.queryForList(
                "SELECT outcome, resource_id FROM mercato_iam.audit_logs WHERE correlation_id = ?",
                missingCorr
        );
        assertThat(missingAudits).hasSize(1);
        assertThat(missingAudits.getFirst().get("outcome")).isEqualTo("DENIED");
        assertThat(missingAudits.getFirst().get("resource_id")).isEqualTo(missingId.toString());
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

        assertThatThrownBy(() -> jdbcTemplate.execute("TRUNCATE TABLE mercato_iam.audit_logs"))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");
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
        assertProblemDetail(wrongIssResp, 401, "UNAUTHORIZED", wrongIssCorr);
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
        assertProblemDetail(wrongAudResp, 401, "UNAUTHORIZED", wrongAudCorr);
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
        assertProblemDetail(expiredResp, 401, "UNAUTHORIZED", expiredCorr);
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
        assertProblemDetail(tamperedResp, 401, "UNAUTHORIZED", tamperedCorr);
        assertNoAuditLogForCorrelation(tamperedCorr);
    }

    private void assertProblemDetail(
            HttpResponse<String> response,
            int expectedStatus,
            String expectedCode,
            String expectedCorrelationId
    ) throws Exception {
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        assertThat(contentType).startsWith("application/problem+json");
        JsonNode body = objectMapper.readTree(response.body());
        assertThat(body.get("status").asInt()).isEqualTo(expectedStatus);
        assertThat(body.get("type").asText()).startsWith("https://mercato.dev/problems/");
        assertThat(body.get("title").asText()).isNotBlank();
        assertThat(body.get("detail").asText()).isNotBlank();
        assertThat(body.get("code").asText()).isEqualTo(expectedCode);
        assertThat(body.get("correlationId").asText()).isEqualTo(expectedCorrelationId);
        assertThat(body.has("details")).isTrue();
        assertThat(response.body()).doesNotContain("Exception", "java.");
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
