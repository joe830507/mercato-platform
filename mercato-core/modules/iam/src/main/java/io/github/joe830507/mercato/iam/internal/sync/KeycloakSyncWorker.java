package io.github.joe830507.mercato.iam.internal.sync;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.internal.security.LogSanitizer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Brings Keycloak in line with {@code accounts} (section 5.2 of the IAM design). Retries for as long as it takes;
 * no transaction or lock is open while it calls Keycloak. Several threads and instances may run at the same time.
 *
 * <p>Runs on its own threads: {@code @Scheduled} methods share a single one, so a slow Keycloak would stop the
 * outbox relay. The scheduler is not a bean, because Spring would then use it for {@code @Scheduled} too.
 */
class KeycloakSyncWorker implements DisposableBean {

    static final String OLDEST_PENDING_METRIC = "mercato_iam_keycloak_sync_oldest_pending_seconds";
    static final String FAILED_METRIC = "mercato_iam_keycloak_sync_failed_total";

    /** Must be longer than {@link #TASK_TIMEOUT}, so a task is only taken over from a worker that has stopped. */
    static final Duration LEASE = Duration.ofSeconds(60);
    private static final Duration TASK_TIMEOUT = Duration.ofSeconds(20);
    private static final long MAX_BACKOFF_MILLIS = 30_000;
    private static final int THREADS = 4;
    private static final Duration GAUGE_INTERVAL = Duration.ofSeconds(5);
    /** The client of the admin frontend in the staff realm. */
    private static final String STAFF_CLIENT_ID = "mercato-admin";

    private static final Logger log = LoggerFactory.getLogger(KeycloakSyncWorker.class);

    private final KeycloakSyncTaskRepository tasks;
    private final Map<ActorRealm, KeycloakAdminClient> keycloak;
    private final Duration pollInterval;
    private final String staffSetupRedirectUri;
    private final Clock clock;
    private final Counter failedCounter;
    private final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    private volatile Instant oldestPendingSince;
    private volatile boolean stopping;

    KeycloakSyncWorker(
            KeycloakSyncTaskRepository tasks,
            Map<ActorRealm, KeycloakAdminClient> keycloak,
            Duration pollInterval,
            String staffSetupRedirectUri,
            Clock clock,
            MeterRegistry meterRegistry
    ) {
        this.tasks = tasks;
        this.keycloak = keycloak;
        this.pollInterval = pollInterval;
        this.staffSetupRedirectUri = staffSetupRedirectUri;
        this.clock = clock;
        this.failedCounter = Counter.builder(FAILED_METRIC)
                .description("Failed attempts to sync an account to Keycloak; each is retried")
                .register(meterRegistry);
        Gauge.builder(OLDEST_PENDING_METRIC, this, KeycloakSyncWorker::oldestPendingSeconds)
                .description("How long the oldest unfinished Keycloak sync task has been waiting")
                .register(meterRegistry);
        // One extra thread, so the gauge stays current while all workers wait for Keycloak.
        scheduler.setPoolSize(THREADS + 1);
        scheduler.setThreadNamePrefix("keycloak-sync-");
        scheduler.setDaemon(true);
        // Lets running tasks finish instead of leaving their leases to expire.
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationMillis(TASK_TIMEOUT.plusSeconds(5).toMillis());
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        scheduler.initialize();
        for (int i = 0; i < THREADS; i++) {
            scheduler.scheduleWithFixedDelay(this::runPending, pollInterval);
        }
        scheduler.scheduleWithFixedDelay(this::refreshOldestPending, GAUGE_INTERVAL);
    }

    @Override
    public void destroy() {
        stopping = true;
        scheduler.shutdown();
    }

    private void runPending() {
        try {
            boolean found;
            do {
                found = !stopping && runNext();
            } while (found);
        } catch (RuntimeException ex) {
            log.error("KEYCLOAK_SYNC_FAILURE: could not read or update the sync tasks; trying again", ex);
        }
    }

    /**
     * Processes one task. If the process dies on the way, the lease expires and another worker repeats the task.
     *
     * @return {@code false} if no task was due
     */
    boolean runNext() {
        long deadlineNanos = System.nanoTime() + TASK_TIMEOUT.toNanos();
        Optional<KeycloakSyncTask> claimed = tasks.claim(LEASE);
        if (claimed.isEmpty()) {
            return false;
        }
        KeycloakSyncTask task = claimed.get();
        boolean stillOwner;
        try {
            boolean setupEmailPostponed = apply(task, deadlineNanos);
            stillOwner = tasks.complete(task, setupEmailPostponed);
        } catch (KeycloakSyncException ex) {
            failedCounter.increment();
            Duration delay = backoff(task.attemptCount());
            stillOwner = tasks.fail(task, delay, ex.getMessage());
            log.atLevel(ex.needsAttention() ? Level.ERROR : Level.WARN).log(
                    "KEYCLOAK_SYNC_FAILURE: account={}, attempt={}, error={}; next attempt in {} ms",
                    LogSanitizer.sanitize(task.accountId()), task.attemptCount() + 1, ex.getMessage(),
                    delay.toMillis());
        }
        if (!stillOwner) {
            log.warn("Keycloak sync lease was lost, syncing the account again: account={}",
                    LogSanitizer.sanitize(task.accountId()));
            tasks.requestResync(task.accountId());
        }
        return true;
    }

    /**
     * @return whether a setup email has to wait until the account is active again
     */
    private boolean apply(KeycloakSyncTask task, long deadlineNanos) {
        // Read after the claim: any later change raises requested_version, so the task runs again.
        KeycloakSyncTaskRepository.Account account = tasks.findAccount(task.accountId());
        KeycloakAdminClient.User user = keycloak.get(account.realm()).open(task.accountId(), deadlineNanos);
        if (!account.active()) {
            // Disabling keeps the sessions, and they would work again once the account is enabled.
            user.setEnabled(false);
            user.logout();
            return task.setupEmailRequested();
        }
        // Enabling a user who is already enabled would lift a brute force lockout.
        if (!user.isEnabled()) {
            user.setEnabled(true);
        }
        if (task.logoutRequested()) {
            user.logout();
        }
        if (task.unlockRequested()) {
            user.unlock();
        }
        if (task.setupEmailRequested()) {
            sendSetupEmail(user, account.realm(), task.accountId());
        }
        return false;
    }

    /** Asks only for what is missing, so nobody has to replace a credential that works. */
    private void sendSetupEmail(KeycloakAdminClient.User user, ActorRealm realm, String accountId) {
        if (realm != ActorRealm.STAFF) {
            log.error("Ignored a setup email request, which is for staff only: account={}",
                    LogSanitizer.sanitize(accountId));
            return;
        }
        Set<String> credentials = user.credentialTypes();
        List<String> actions = new ArrayList<>();
        if (!credentials.contains("password")) {
            actions.add("UPDATE_PASSWORD");
        }
        if (!credentials.contains("otp")) {
            actions.add("CONFIGURE_TOTP");
        }
        if (!actions.isEmpty()) {
            user.sendActionsEmail(actions, STAFF_CLIENT_ID, staffSetupRedirectUri);
        }
    }

    /** Doubles from 1 to 30 seconds, then takes a random 50 to 100 percent so that tasks spread out. */
    static Duration backoff(int attemptCount) {
        long millis = Math.min(MAX_BACKOFF_MILLIS, 1_000L << Math.min(attemptCount, 5));
        return Duration.ofMillis(ThreadLocalRandom.current().nextLong(millis / 2, millis + 1));
    }

    /** Keeps the last value when the database is unavailable, so the age goes on rising. */
    void refreshOldestPending() {
        try {
            oldestPendingSince = tasks.oldestPendingSince().orElse(null);
        } catch (RuntimeException ex) {
            log.warn("Could not read the oldest pending Keycloak sync task: {}", ex.getClass().getSimpleName());
        }
    }

    private double oldestPendingSeconds() {
        Instant since = oldestPendingSince;
        return since == null ? 0 : Math.max(0, Duration.between(since, clock.instant()).toMillis() / 1000.0);
    }
}
