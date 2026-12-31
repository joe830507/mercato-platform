package io.github.joe830507.mercato.iam.internal.sync;

import static io.github.joe830507.mercato.iam.internal.jooq.Tables.KEYCLOAK_SYNC_TASKS;
import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.internal.jooq.tables.records.KeycloakSyncTasksRecord;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Covers leases and retries with a clock the test moves and a stand-in for Keycloak that can fail or change the
 * database in the middle of a call. {@code KeycloakSyncIntegrationTest} covers the real Keycloak.
 */
@Testcontainers
class KeycloakSyncWorkerTest {

    private static final String ACCOUNT = "account-1";
    private static final Instant START = Instant.parse("2026-12-30T00:00:00Z");

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    private static DSLContext dsl;

    private final MovableClock clock = new MovableClock();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private volatile int status = 204;
    private volatile Runnable duringCall = () -> { };
    private HttpServer server;
    private KeycloakSyncTaskRepository tasks;
    private KeycloakSyncWorker worker;

    @BeforeAll
    static void migrate() {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUser(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        Flyway.configure().dataSource(dataSource).schemas("mercato_iam")
                .locations("classpath:db/migration/iam").load().migrate();
        dsl = DSL.using(dataSource, SQLDialect.POSTGRES);
    }

    @BeforeEach
    void start() throws IOException {
        dsl.execute("DELETE FROM mercato_iam.keycloak_sync_tasks");
        dsl.execute("DELETE FROM mercato_iam.accounts");
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(executor);
        server.createContext("/realms/", exchange -> {
            byte[] body = "{\"access_token\":\"test-only\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/admin/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String query = exchange.getRequestURI().getRawQuery();
            calls.add((exchange.getRequestMethod() + " " + path.substring(path.indexOf("/users/") + 7)
                    + (query == null ? "" : "?" + query) + " " + body).strip());
            duringCall.run();
            if (status == 204 && exchange.getRequestMethod().equals("GET")) {
                byte[] user = "{\"enabled\":true}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, user.length);
                exchange.getResponseBody().write(user);
            } else {
                exchange.sendResponseHeaders(status, -1);
            }
            exchange.close();
        });
        server.start();
        tasks = new KeycloakSyncTaskRepository(dsl, clock);
        KeycloakAdminClient keycloak = new KeycloakAdminClient(JsonMapper.builder().build(),
                "http://localhost:" + server.getAddress().getPort() + "/realms/test", "sync", "test-only");
        worker = new KeycloakSyncWorker(tasks, Map.of(ActorRealm.BUYER, keycloak, ActorRealm.STAFF, keycloak),
                Duration.ofMillis(500), "", clock, meters);
    }

    @AfterEach
    void stop() {
        server.stop(0);
        executor.shutdownNow();
    }

    @Test
    void repeatedRequestsShareOneRowAndKeepTheOldestWaitingTime() {
        account(ACCOUNT, "BUYER", "ACTIVE");
        requestLogout(ACCOUNT);
        clock.advance(Duration.ofSeconds(10));
        requestLogout(ACCOUNT);

        KeycloakSyncTasksRecord row = row();
        assertThat(row.getRequestedVersion()).isEqualTo(2);
        assertThat(row.getPendingSince()).isEqualTo(START);
        assertThat(row.getNextAttemptAt()).isEqualTo(clock.instant());

        assertThat(worker.runNext()).isTrue();
        assertThat(calls).containsExactly("GET " + ACCOUNT, "POST " + ACCOUNT + "/logout");
        assertSynced(2);
        assertThat(worker.runNext()).isFalse();

        clock.advance(Duration.ofSeconds(10));
        requestLogout(ACCOUNT);
        assertThat(row().getPendingSince()).as("waiting starts over").isEqualTo(clock.instant());
    }

    @Test
    void disabledAccountIsDisabledBeforeItIsLoggedOut() {
        account(ACCOUNT, "STAFF", "DISABLED");
        requestLogout(ACCOUNT);

        worker.runNext();

        assertThat(calls).containsExactly("PUT " + ACCOUNT + " {\"enabled\":false}", "POST " + ACCOUNT + "/logout");
        assertSynced(1);
    }

    @Test
    void crashedWorkersTaskIsTakenOverOnlyAfterItsLeaseExpires() {
        account(ACCOUNT, "BUYER", "ACTIVE");
        requestLogout(ACCOUNT);
        assertThat(tasks.claim(KeycloakSyncWorker.LEASE)).as("claimed by a worker that then dies").isPresent();

        clock.advance(KeycloakSyncWorker.LEASE.minusMillis(1));
        assertThat(worker.runNext()).isFalse();
        assertThat(calls).isEmpty();

        clock.advance(Duration.ofMillis(1));
        assertThat(worker.runNext()).isTrue();
        assertThat(calls).contains("POST " + ACCOUNT + "/logout");
        assertSynced(1);
    }

    @Test
    void workerThatLostItsLeaseHasTheAccountSyncedAgain() {
        account(ACCOUNT, "BUYER", "ACTIVE");
        requestLogout(ACCOUNT);
        duringCall = once(() -> {
            // This worker stalls. Another one takes over and finishes first.
            clock.advance(KeycloakSyncWorker.LEASE);
            KeycloakSyncTask other = tasks.claim(KeycloakSyncWorker.LEASE).orElseThrow();
            assertThat(tasks.complete(other, false)).isTrue();
            assertThat(row().getPendingSince()).isNull();
        });

        worker.runNext();

        KeycloakSyncTasksRecord row = row();
        assertThat(row.getRequestedVersion()).isEqualTo(2);
        assertThat(row.getSyncedVersion()).isEqualTo(1);
        assertThat(row.getPendingSince()).isEqualTo(clock.instant());
        assertThat(worker.runNext()).isTrue();
        assertSynced(2);
    }

    @Test
    void failureAfterLosingTheLeaseLeavesTheNewOwnerAloneButSyncsAgain() {
        account(ACCOUNT, "BUYER", "ACTIVE");
        requestLogout(ACCOUNT);
        KeycloakSyncTask[] other = new KeycloakSyncTask[1];
        duringCall = once(() -> {
            clock.advance(KeycloakSyncWorker.LEASE);
            other[0] = tasks.claim(KeycloakSyncWorker.LEASE).orElseThrow();
        });
        status = 503;

        worker.runNext();

        KeycloakSyncTasksRecord row = row();
        assertThat(row.getLeaseOwner()).isEqualTo(other[0].leaseOwner());
        assertThat(row.getAttemptCount()).isZero();
        assertThat(row.getRequestedVersion()).isEqualTo(2);
        assertThat(row.getPendingSince()).isEqualTo(START);
        assertThat(tasks.complete(other[0], false)).isTrue();
        assertThat(row().getLogoutRequested()).as("still to do for version 2").isTrue();
        status = 204;
        assertThat(worker.runNext()).isTrue();
        assertSynced(2);
    }

    @Test
    void changeDuringTheSyncIsSyncedInAnotherRound() {
        account(ACCOUNT, "BUYER", "ACTIVE");
        requestLogout(ACCOUNT);
        duringCall = once(() -> {
            dsl.execute("UPDATE mercato_iam.accounts SET status = 'SUSPENDED'");
            requestLogout(ACCOUNT);
        });

        worker.runNext();

        KeycloakSyncTasksRecord row = row();
        assertThat(row.getSyncedVersion()).isEqualTo(1);
        assertThat(row.getLogoutRequested()).isTrue();
        assertThat(row.getPendingSince()).isEqualTo(START);
        calls.clear();
        assertThat(worker.runNext()).isTrue();
        assertThat(calls).first().isEqualTo("PUT " + ACCOUNT + " {\"enabled\":false}");
        assertSynced(2);
    }

    @Test
    void changeDuringAFailedSyncIsRetriedAtOnce() {
        account(ACCOUNT, "BUYER", "ACTIVE");
        requestLogout(ACCOUNT);
        duringCall = once(() -> requestLogout(ACCOUNT));
        status = 500;

        worker.runNext();

        assertThat(row().getAttemptCount()).isZero();
        assertThat(row().getNextAttemptAt()).isEqualTo(clock.instant());
        assertThat(row().getLeaseOwner()).isNull();
    }

    @Test
    void retriesNeverStopAndSyncResumesWithin30SecondsOfALongOutage() {
        account(ACCOUNT, "BUYER", "ACTIVE");
        requestLogout(ACCOUNT);
        status = 503;
        int attempts = 0;
        while (clock.instant().isBefore(START.plus(Duration.ofMinutes(15)))) {
            assertThat(worker.runNext()).isTrue();
            attempts++;
            KeycloakSyncTasksRecord row = row();
            assertThat(row.getAttemptCount()).isEqualTo(attempts);
            assertThat(row.getPendingSince()).isEqualTo(START);
            assertThat(row.getLastError()).isEqualTo("HTTP_503 read-user");
            Duration wait = Duration.between(clock.instant(), row.getNextAttemptAt());
            assertThat(wait).isBetween(Duration.ofMillis(500), Duration.ofSeconds(30));
            assertThat(worker.runNext()).as("not due yet").isFalse();
            clock.advance(wait);
        }
        assertThat(meters.get(KeycloakSyncWorker.FAILED_METRIC).counter().count()).isEqualTo(attempts);
        worker.refreshOldestPending();
        assertThat(oldestPendingSeconds()).isGreaterThanOrEqualTo(15 * 60);

        status = 204;
        assertThat(worker.runNext()).isTrue();
        assertSynced(1);
        worker.refreshOldestPending();
        assertThat(oldestPendingSeconds()).isZero();
    }

    @Test
    void missingUserIsRetriedLikeAnyOtherFailure() {
        account(ACCOUNT, "STAFF", "DISABLED");
        requestLogout(ACCOUNT);
        status = 404;

        worker.runNext();

        assertThat(row().getLastError()).isEqualTo("HTTP_404 disable");
        assertThat(row().getPendingSince()).isEqualTo(START);
    }

    @Test
    void unansweredCallTimesOutAndReleasesTheLease() {
        account(ACCOUNT, "BUYER", "ACTIVE");
        requestLogout(ACCOUNT);
        CountDownLatch finished = new CountDownLatch(1);
        duringCall = () -> {
            try {
                finished.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        };
        long started = System.nanoTime();

        worker.runNext();

        assertThat(Duration.ofNanos(System.nanoTime() - started))
                .isBetween(Duration.ofSeconds(5), Duration.ofSeconds(15));
        assertThat(row().getLastError()).isEqualTo("TIMEOUT read-user");
        assertThat(row().getLeaseOwner()).isNull();
        finished.countDown();
    }

    @Test
    void setupLinkLastsOneHourAlsoWithoutARedirectUri() {
        account(ACCOUNT, "STAFF", "ACTIVE");
        requestLogout(ACCOUNT);
        dsl.execute("UPDATE mercato_iam.keycloak_sync_tasks SET setup_email_requested = TRUE");

        worker.runNext();

        assertThat(calls).contains("PUT " + ACCOUNT
                + "/execute-actions-email?lifespan=3600 [\"UPDATE_PASSWORD\",\"CONFIGURE_TOTP\"]");
    }

    @Test
    void setupEmailOfADisabledAccountWaitsUntilItIsEnabled() {
        account(ACCOUNT, "STAFF", "DISABLED");
        requestLogout(ACCOUNT);
        dsl.execute("UPDATE mercato_iam.keycloak_sync_tasks SET setup_email_requested = TRUE, unlock_requested = TRUE");

        worker.runNext();

        KeycloakSyncTasksRecord row = row();
        assertThat(row.getPendingSince()).isNull();
        assertThat(row.getSetupEmailRequested()).isTrue();
        assertThat(row.getLogoutRequested()).isFalse();
        assertThat(row.getUnlockRequested()).isFalse();
    }

    @Test
    void parallelWorkersNeverClaimTheSameTask() throws Exception {
        for (int i = 0; i < 40; i++) {
            account("account-" + i, "BUYER", "ACTIVE");
            requestLogout("account-" + i);
        }
        CyclicBarrier barrier = new CyclicBarrier(8);
        List<String> claimed = new CopyOnWriteArrayList<>();
        List<Future<?>> workers = new CopyOnWriteArrayList<>();
        for (int i = 0; i < 8; i++) {
            workers.add(executor.submit(() -> {
                barrier.await();
                // SKIP LOCKED may find nothing while others hold the last rows, so keep trying until all are taken.
                while (claimed.size() < 40) {
                    tasks.claim(KeycloakSyncWorker.LEASE).ifPresent(task -> claimed.add(task.accountId()));
                }
                return null;
            }));
        }
        for (Future<?> future : workers) {
            future.get();
        }
        assertThat(claimed).hasSize(40).doesNotHaveDuplicates();
    }

    @Test
    void backoffDoublesUpTo30Seconds() {
        int[] seconds = {1, 2, 4, 8, 16, 30, 30};
        for (int i = 0; i < 1_000; i++) {
            for (int attempt = 0; attempt < seconds.length; attempt++) {
                assertThat(KeycloakSyncWorker.backoff(attempt).toMillis())
                        .isBetween(seconds[attempt] * 500L, seconds[attempt] * 1_000L);
            }
            assertThat(KeycloakSyncWorker.backoff(Integer.MAX_VALUE).toMillis()).isBetween(15_000L, 30_000L);
        }
    }

    private void requestLogout(String accountId) {
        new KeycloakSyncRequests(dsl).request(accountId, KeycloakSyncRequests.Action.LOGOUT, clock.instant());
    }

    private void assertSynced(long version) {
        KeycloakSyncTasksRecord row = row();
        assertThat(row.getSyncedVersion()).isEqualTo(version);
        assertThat(row.getRequestedVersion()).isEqualTo(version);
        assertThat(row.getPendingSince()).isNull();
        assertThat(row.getLogoutRequested()).isFalse();
        assertThat(row.getAttemptCount()).isZero();
        assertThat(row.getLastError()).isNull();
        assertThat(row.getLeaseOwner()).isNull();
        assertThat(row.getLeaseUntil()).isNull();
    }

    private double oldestPendingSeconds() {
        return meters.get(KeycloakSyncWorker.OLDEST_PENDING_METRIC).gauge().value();
    }

    private static KeycloakSyncTasksRecord row() {
        return dsl.selectFrom(KEYCLOAK_SYNC_TASKS).where(KEYCLOAK_SYNC_TASKS.ACCOUNT_ID.eq(ACCOUNT)).fetchSingle();
    }

    private static void account(String accountId, String realm, String status) {
        dsl.execute("""
                INSERT INTO mercato_iam.accounts (account_id, realm_type, status, version, created_at, updated_at)
                VALUES (?, ?, ?, 1, now(), now())
                """, accountId, realm, status);
    }

    /** Runs the action during the first call only. */
    private Runnable once(Runnable action) {
        return () -> {
            duringCall = () -> { };
            action.run();
        };
    }

    private static final class MovableClock extends Clock {

        private volatile Instant now = START;

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
