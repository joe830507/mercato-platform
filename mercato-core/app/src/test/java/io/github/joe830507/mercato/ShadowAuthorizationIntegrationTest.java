package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** With {@code shadow} the token decides every response, and the database is only compared with it. */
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
                "mercato.security.authorization-source=shadow"
        }
)
@Import(TestTokens.Decoders.class)
class ShadowAuthorizationIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
    }

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MeterRegistry meters;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private AccountRows rows;

    @BeforeEach
    void setUp() {
        rows = new AccountRows(jdbc);
    }

    @Test
    void matchingAccountsReportNothing() throws Exception {
        double before = allMismatches();
        long lookupsBefore = meters.get("mercato_iam_authz_lookup_seconds").timer().count();
        String admin = newId();
        rows.create(admin, "STAFF", "ACTIVE", "SUPER_ADMIN");
        String operator = newId();
        rows.create(operator, "STAFF", "ACTIVE", "OPS_ADMIN");
        String buyer = newId();

        assertThat(assertStatus(200, "/api/v1/admin/me", TestTokens.staff(admin, "ADMIN")))
                .contains("payment:refund:manual_settle").doesNotContain("payment:own:");
        assertThat(assertStatus(200, "/api/v1/admin/me", TestTokens.staff(operator, "OPERATOR")))
                .contains("payment:refund:retry", "payment:reconciliation:resolve")
                .doesNotContain("payment:refund:manual_settle", "payment:own:");
        assertThat(assertStatus(200, "/api/v1/me", TestTokens.buyer(buyer, "BUYER")))
                .contains("payment:own:create", "payment:own:read")
                .doesNotContain("payment:refund:", "payment:reconciliation:");

        assertThat(rows.accounts(buyer)).as("shadow already creates buyer accounts").isEqualTo(1);
        assertThat(allMismatches()).isEqualTo(before);
        // The new buyer needs a second query after the account is created.
        assertThat(meters.get("mercato_iam_authz_lookup_seconds").timer().count()).isEqualTo(lookupsBefore + 4);
    }

    @Test
    void differencesAreCountedButTheTokenDecides() throws Exception {
        String missing = newId();
        assertMismatch("account_missing", 200, "/api/v1/admin/me", TestTokens.staff(missing, "ADMIN"));
        assertThat(rows.accounts(missing)).isZero();

        String suspended = newId();
        rows.create(suspended, "BUYER", "SUSPENDED", "BUYER");
        assertMismatch("account_not_active", 200, "/api/v1/me", TestTokens.buyer(suspended, "BUYER"));

        String demoted = newId();
        rows.create(demoted, "STAFF", "ACTIVE", "OPS_ADMIN");
        assertMismatch("permissions", 200, "/api/v1/admin/audit-logs", TestTokens.staff(demoted, "ADMIN"));

        String promoted = newId();
        rows.create(promoted, "STAFF", "ACTIVE", "SUPER_ADMIN");
        assertMismatch("permissions", 403, "/api/v1/admin/audit-logs", TestTokens.staff(promoted, "OPERATOR"));

        String unverified = newId();
        assertMismatch("email_not_verified", 200, "/api/v1/me", TestTokens.unverifiedBuyer(unverified));
        assertThat(rows.accounts(unverified)).isZero();
    }

    @Test
    void databaseFailureDoesNotAffectTheResponse() throws Exception {
        String buyer = TestTokens.buyer(newId(), "BUYER");
        double before = meters.get("mercato_iam_authz_shadow_failed_total").counter().count();

        new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
            jdbc.execute("LOCK TABLE mercato_iam.accounts IN ACCESS EXCLUSIVE MODE");
            try {
                assertStatus(200, "/api/v1/me", buyer);
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        });

        assertThat(meters.get("mercato_iam_authz_shadow_failed_total").counter().count()).isEqualTo(before + 1);
    }

    private void assertMismatch(String reason, int status, String path, String token) throws Exception {
        double before = mismatches(reason);
        assertStatus(status, path, token);
        assertThat(mismatches(reason)).as(reason).isEqualTo(before + 1);
    }

    private String assertStatus(int status, String path, String token) throws Exception {
        var response = TestTokens.get(port, path, token);
        assertThat(response.statusCode()).as(path).isEqualTo(status);
        return response.body();
    }

    private double mismatches(String reason) {
        return meters.get("mercato_iam_authz_shadow_mismatch_total").tag("reason", reason).counter().count();
    }

    private double allMismatches() {
        return meters.get("mercato_iam_authz_shadow_mismatch_total").counters().stream()
                .mapToDouble(counter -> counter.count()).sum();
    }

    private static String newId() {
        return UUID.randomUUID().toString();
    }
}
