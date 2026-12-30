package io.github.joe830507.mercato.iam.internal.audit;

import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Deletes expired client IP addresses and User-Agents once a day. Also runs shortly after startup, so
 * that restarts cannot keep postponing it. Several instances may run it at the same time.
 */
@Component
@EnableScheduling
@ConditionalOnProperty(name = "mercato.iam.audit.client-info-purge-enabled", havingValue = "true", matchIfMissing = true)
public class AuditClientInfoPurgeJob {

    private static final Logger log = LoggerFactory.getLogger(AuditClientInfoPurgeJob.class);

    private final AuditLogRepository repository;

    public AuditClientInfoPurgeJob(AuditLogRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
    }

    @Scheduled(initialDelayString = "PT1M", fixedDelayString = "PT24H")
    public void purgeExpired() {
        try {
            int deleted = repository.deleteExpiredClientInfo();
            log.info("Deleted {} expired audit client info row(s)", deleted);
        } catch (RuntimeException ex) {
            log.error("AUDIT_CLIENT_INFO_PURGE_FAILURE: expired client info was not deleted", ex);
        }
    }
}
