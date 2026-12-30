package io.github.joe830507.mercato.iam.internal.audit;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

/**
 * Deletes expired client IP addresses and User-Agents once a day. Also runs shortly after startup, so
 * that restarts cannot keep postponing it. Several instances may run it at the same time.
 *
 * <p>Runs on its own thread: {@code @Scheduled} methods share a single one, so a slow purge would stop the
 * outbox relay. The scheduler is not a bean, because Spring would then use it for {@code @Scheduled} too.
 */
@Component
@ConditionalOnProperty(name = "mercato.iam.audit.client-info-purge-enabled", havingValue = "true", matchIfMissing = true)
public class AuditClientInfoPurgeJob implements DisposableBean {

    static final int BATCH_SIZE = 1_000;

    private static final Logger log = LoggerFactory.getLogger(AuditClientInfoPurgeJob.class);
    private static final Duration INTERVAL = Duration.ofDays(1);

    private final AuditLogRepository repository;
    private final Duration initialDelay;
    private final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();

    public AuditClientInfoPurgeJob(
            AuditLogRepository repository,
            @Value("${mercato.iam.audit.client-info-purge-initial-delay:1m}") Duration initialDelay
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.initialDelay = Objects.requireNonNull(initialDelay, "initialDelay must not be null");
        scheduler.setThreadNamePrefix("audit-purge-");
        scheduler.setDaemon(true);
        scheduler.setAwaitTerminationMillis(TimeUnit.SECONDS.toMillis(5));
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        scheduler.initialize();
        scheduler.scheduleWithFixedDelay(
                this::purgeExpired, scheduler.getClock().instant().plus(initialDelay), INTERVAL);
    }

    @Override
    public void destroy() {
        scheduler.shutdown();
    }

    public void purgeExpired() {
        int total = 0;
        try {
            int deleted;
            do {
                // Without a surrounding transaction, each batch commits on its own.
                deleted = repository.deleteExpiredClientInfo(BATCH_SIZE);
                total += deleted;
            } while (deleted > 0 && !Thread.currentThread().isInterrupted());
            log.info("Deleted {} expired audit client info row(s)", total);
        } catch (RuntimeException ex) {
            log.error("AUDIT_CLIENT_INFO_PURGE_FAILURE: stopped after deleting {} expired row(s)", total, ex);
        }
    }
}
