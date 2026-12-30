package io.github.joe830507.mercato.iam.internal.audit;

import static io.github.joe830507.mercato.iam.internal.jooq.Tables.AUDIT_CLIENT_INFO;
import static io.github.joe830507.mercato.iam.internal.jooq.Tables.AUDIT_LOGS;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.iam.api.AuditLogRecord;
import io.github.joe830507.mercato.iam.api.AuditOutcome;
import io.github.joe830507.mercato.iam.api.AuditSource;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.SQLDialect;
import org.jooq.conf.ParamType;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Each test runs in a transaction that is rolled back.
 */
class AuditLogRepositoryTest {

    private static final Instant T0 = Instant.parse("2026-06-01T00:00:00Z");
    private static final String EVENT_TIME_INDEX = "Index Scan using idx_audit_logs_event_time";

    private static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    static {
        POSTGRES.start();
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas("mercato_iam")
                .locations("classpath:db/migration/iam")
                .load()
                .migrate();
    }

    private Connection connection;
    private DSLContext dsl;
    private AuditLogRepository repository;

    @BeforeEach
    void beginTransaction() throws SQLException {
        connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        connection.setAutoCommit(false);
        dsl = DSL.using(connection, SQLDialect.POSTGRES);
        repository = new AuditLogRepository(dsl, JsonMapper.builder().build());
    }

    @AfterEach
    void rollBack() throws SQLException {
        connection.rollback();
        connection.close();
    }

    @Test
    void writesAndReadsJsonbAsObjects() {
        Map<String, Object> before = Map.of("status", "ACTIVE", "version", 1);
        Map<String, Object> after = Map.of("permissionCodes", List.of("order:read", "order:ship"), "version", 2);
        Map<String, Object> metadata = Map.of("nested", Map.of("text", "引號 \" 與 \\ 與 '", "flag", true), "ratio", 1.5);
        AuditLogRecord written = auditLog(id(1), AuditOutcome.SUCCESS, null, T0, before, after, metadata);

        repository.insert(written, null);

        assertThat(repository.find(all(null), 10)).containsExactly(written);
        // Stored as JSONB objects, not as strings that contain JSON.
        assertThat(dsl.fetchSingle("""
                SELECT jsonb_typeof(before_state), after_state -> 'permissionCodes' ->> 1, metadata -> 'nested' ->> 'text'
                FROM mercato_iam.audit_logs
                """).intoList()).containsExactly("object", "order:ship", "引號 \" 與 \\ 與 '");
        assertThat(dsl.fetchValue(AUDIT_LOGS.BEFORE_STATE)).isEqualTo(JSONB.valueOf("{\"status\":\"ACTIVE\",\"version\":1}"));
    }

    @Test
    void storesMissingJsonAsSqlNull() {
        AuditLogRecord written = auditLog(id(1), AuditOutcome.DENIED, null, T0, null, null, null);

        repository.insert(written, null);

        assertThat(repository.find(all(null), 10)).containsExactly(written);
        assertThat(dsl.fetchCount(AUDIT_LOGS, AUDIT_LOGS.BEFORE_STATE.isNull()
                .and(AUDIT_LOGS.AFTER_STATE.isNull()).and(AUDIT_LOGS.METADATA.isNull()))).isEqualTo(1);
    }

    @Test
    void readsFailedKeycloakEvents() {
        AuditLogRecord written = auditLog(id(1), AuditOutcome.FAILED, T0.minusSeconds(30), T0, null, null,
                Map.of("error", "invalid_user_credentials", "actorVerified", false));

        repository.insert(written, "kc_1");

        assertThat(repository.find(all(null), 10)).containsExactly(written);
        assertThat(dsl.fetchValue(AUDIT_LOGS.SOURCE_EVENT_KEY)).isEqualTo("kc_1");
    }

    @Test
    void sortsAndFiltersByOccurredAtAndFallsBackToCreatedAt() {
        // Written last, but happened between the two others.
        insert(id(1), null, T0);
        insert(id(2), null, T0.plusSeconds(20));
        insert(id(3), T0.plusSeconds(10), T0.plusSeconds(60));

        assertThat(ids(all(null))).containsExactly(id(2), id(3), id(1));
        assertThat(ids(between(T0.plusSeconds(10), T0.plusSeconds(20)))).containsExactly(id(3));
        assertThat(ids(between(T0, T0.plusSeconds(10)))).containsExactly(id(1));
        assertThat(ids(between(T0.plusSeconds(21), null))).isEmpty();
    }

    @Test
    void pagesWithoutGapsWhenRowsShareATimeOrDifferByMicroseconds() {
        List<UUID> expected = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            // Groups of three share one time; the groups are one microsecond apart. Sources are mixed.
            Instant eventTime = T0.plusNanos(i / 3 * 1000L);
            boolean keycloak = i % 2 == 0;
            insert(id(i), keycloak ? eventTime : null, keycloak ? T0.plusSeconds(99) : eventTime);
            expected.addFirst(id(i));
        }

        List<UUID> paged = new ArrayList<>();
        AuditLogQuery.Position after = null;
        List<AuditLogRecord> page;
        while (!(page = repository.find(all(after), 5)).isEmpty()) {
            page.forEach(row -> paged.add(row.auditId()));
            AuditLogRecord last = page.getLast();
            after = new AuditLogQuery.Position(
                    last.occurredAt() != null ? last.occurredAt() : last.createdAt(), last.auditId());
        }

        assertThat(paged).containsExactlyElementsOf(expected);
    }

    @Test
    void deletesOnlyExpiredClientInfoAndKeepsTheAuditLog() {
        insert(id(1), null, T0);
        insert(id(2), null, T0);
        Instant now = dsl.fetchValue(DSL.select(DSL.currentInstant()));
        repository.insertClientInfo(id(1), "192.0.2.1", "agent", now);
        repository.insertClientInfo(id(2), "2001:db8::1", null, now.plusSeconds(3600));

        assertThat(repository.deleteExpiredClientInfo(10)).isEqualTo(1);

        assertThat(dsl.fetchValues(AUDIT_CLIENT_INFO.AUDIT_ID)).containsExactly(id(2));
        assertThat(ids(all(null))).containsExactly(id(2), id(1));
    }

    @Test
    void largeTableIsReadThroughTheEventTimeIndexWithoutSorting() {
        // 200,000 rows, one per minute. Every third one is a Keycloak event written 30 seconds later.
        dsl.execute("""
                INSERT INTO mercato_iam.audit_logs (audit_id, actor_id, actor_role, actor_realm, action,
                    resource_type, resource_id, outcome, metadata, correlation_id, created_at,
                    source, source_event_key, occurred_at)
                SELECT gen_random_uuid(), 'actor-' || n % 500, 'BUYER', 'mercato-buyer', 'LOGIN',
                    'account', 'account-' || n % 500, CASE WHEN n % 10 = 0 THEN 'FAILED' ELSE 'SUCCESS' END,
                    '{"realm": "mercato-buyer"}', 'c-' || n,
                    t + CASE WHEN n % 3 = 0 THEN interval '30 seconds' ELSE interval '0' END,
                    CASE WHEN n % 3 = 0 THEN 'KEYCLOAK' ELSE 'MERCATO' END,
                    CASE WHEN n % 3 = 0 THEN 'kc_' || n END,
                    CASE WHEN n % 3 = 0 THEN t END
                FROM (SELECT n, timestamptz '2026-01-01T00:00:00Z' + n * interval '1 minute' AS t
                      FROM generate_series(1, 200000) AS n) AS numbers
                """);
        dsl.execute("ANALYZE mercato_iam.audit_logs");
        AuditLogQuery.Position middle = new AuditLogQuery.Position(Instant.parse("2026-03-10T00:00:00Z"), id(1));

        assertThat(plan(all(null))).contains(EVENT_TIME_INDEX).doesNotContain("Sort", "Seq Scan");
        assertThat(plan(all(middle))).contains(EVENT_TIME_INDEX, "Index Cond: (ROW(COALESCE(")
                .doesNotContain("Sort", "Seq Scan", "Rows Removed by Filter");
        assertThat(plan(between(Instant.parse("2026-02-01T00:00:00Z"), Instant.parse("2026-02-02T00:00:00Z"))))
                .contains(EVENT_TIME_INDEX, "Index Cond: ((COALESCE(")
                .doesNotContain("Sort", "Seq Scan", "Rows Removed by Filter");
        assertThat(plan(new AuditLogQuery("actor-7", null, null, null, null, null, null))).doesNotContain("Seq Scan");
        assertThat(plan(new AuditLogQuery(null, "account", "account-7", null, null, null, middle)))
                .doesNotContain("Seq Scan");
    }

    private String plan(AuditLogQuery query) {
        String sql = repository.pageQuery(query, 21).getSQL(ParamType.INLINED);
        String plan = String.join("\n", dsl.fetch("EXPLAIN (ANALYZE, BUFFERS) " + sql).getValues(0, String.class));
        return plan;
    }

    private void insert(UUID auditId, Instant occurredAt, Instant createdAt) {
        repository.insert(
                auditLog(auditId, AuditOutcome.SUCCESS, occurredAt, createdAt, null, null, null),
                occurredAt == null ? null : "kc_" + auditId);
    }

    private List<UUID> ids(AuditLogQuery query) {
        return repository.find(query, 100).stream().map(AuditLogRecord::auditId).toList();
    }

    private static AuditLogQuery all(AuditLogQuery.Position after) {
        return new AuditLogQuery(null, null, null, null, null, null, after);
    }

    private static AuditLogQuery between(Instant from, Instant to) {
        return new AuditLogQuery(null, null, null, null, from, to, null);
    }

    private static UUID id(int number) {
        return new UUID(0x7000L, 0x8000000000000000L + number);
    }

    private static AuditLogRecord auditLog(
            UUID auditId, AuditOutcome outcome, Instant occurredAt, Instant createdAt,
            Map<String, Object> beforeState, Map<String, Object> afterState, Map<String, Object> metadata
    ) {
        return new AuditLogRecord(auditId, "actor", "BUYER", "mercato-buyer", "LOGIN", "account", "account-1",
                outcome, beforeState, afterState, null, metadata, "corr", null,
                occurredAt == null ? AuditSource.MERCATO : AuditSource.KEYCLOAK, occurredAt, createdAt);
    }
}
