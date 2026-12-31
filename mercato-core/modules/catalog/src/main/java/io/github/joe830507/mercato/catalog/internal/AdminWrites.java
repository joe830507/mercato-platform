package io.github.joe830507.mercato.catalog.internal;

import io.github.joe830507.mercato.catalog.api.CatalogException;
import io.github.joe830507.mercato.catalog.api.CatalogException.Reason;
import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * How every write of the admin API is run and audited (section 8.1 of the catalog design). The change and its
 * {@code SUCCESS} row share one transaction. A {@code 404} or {@code 409} is recorded as {@code DENIED} in a
 * transaction of its own, after the change has been rolled back; a {@code 400} is not audited.
 */
@Component
class AdminWrites {

    private static final Logger log = LoggerFactory.getLogger(AdminWrites.class);

    /**
     * @param resourceType {@code category}, {@code product} or {@code sku}
     * @param targetId the ID named in the URL; {@code null} when creating
     * @param reason already validated; may be {@code null}
     * @param productId the product of a SKU command, kept in the metadata of both outcomes; {@code null} otherwise
     */
    record Command(String action, String resourceType, String targetId, String reason, String productId) {

        Command(String action, String resourceType, String targetId, String reason) {
            this(action, resourceType, targetId, reason, null);
        }
    }

    /**
     * What a command did.
     *
     * @param before audited fields before the change; {@code null} when creating
     * @param after audited fields after the change; {@code null} when deleting
     * @param changed false if the command changed nothing, so that there is nothing to audit
     * @param metadata what the states leave out; may be {@code null}
     */
    record Change<T>(
            T response, String resourceId, Map<String, Object> before, Map<String, Object> after, boolean changed,
            Map<String, Object> metadata) {

        Change(T response, String resourceId, Map<String, Object> before, Map<String, Object> after,
                boolean changed) {
            this(response, resourceId, before, after, changed, null);
        }
    }

    private final AuditLogWriter auditLog;
    private final ActorContext actorContext;
    private final TransactionTemplate transaction;
    private final Counter auditWriteFailed;

    AdminWrites(
            AuditLogWriter auditLog,
            ActorContext actorContext,
            PlatformTransactionManager transactionManager,
            MeterRegistry meterRegistry) {
        this.auditLog = auditLog;
        this.actorContext = actorContext;
        this.transaction = new TransactionTemplate(transactionManager);
        // The same counter as the IAM module's, which alerts watch.
        this.auditWriteFailed = meterRegistry.counter("mercato_audit_write_failed_total");
    }

    /**
     * @param change runs inside the transaction. The state it reports as {@code before} must be read under the
     *     lock that the command takes, keeping the order category, then product.
     * @throws AdminRejectedException if the catalog refuses the command
     */
    <T> T run(Command command, Supplier<Change<T>> change) {
        AuthenticatedActor actor = actorContext.requireStaff();
        try {
            return transaction.execute(tx -> {
                Change<T> done = change.get();
                if (done.changed()) {
                    AuditLogEntry.Builder success = entry(actor, command, done.resourceId())
                            .beforeState(done.before())
                            .afterState(done.after());
                    Map<String, Object> metadata = metadata(command, done.metadata());
                    if (!metadata.isEmpty()) {
                        success.metadata(metadata);
                    }
                    auditLog.recordSuccess(success.build());
                }
                return done.response();
            });
        } catch (CatalogException ex) {
            if (ex.reason() == Reason.DUPLICATE_ID) {
                throw ex; // IDs are generated here, so this is a fault of the server.
            }
            AdminRejectedException rejected = AdminRejectedException.of(
                    ex, command.resourceType().equals("category") && command.targetId() != null);
            if (rejected.status() != HttpStatus.BAD_REQUEST) {
                recordDenied(actor, command, rejected.code());
            }
            throw rejected;
        }
    }

    private void recordDenied(AuthenticatedActor actor, Command command, String code) {
        // A malformed ID names nothing and may hold anything, so it is not stored.
        String resourceId = Fields.isId(command.targetId()) ? command.targetId() : "unknown";
        try {
            auditLog.recordDenied(entry(actor, command, resourceId).metadata(metadata(command, Map.of("code", code))).build());
        } catch (RuntimeException ex) {
            // The rejection stands even if it cannot be recorded.
            auditWriteFailed.increment();
            log.error("AUDIT_WRITE_FAILURE: failed to persist DENIED audit log for {} (target={}, correlation_id={})",
                    command.action(), resourceId, actor.correlationId(), ex);
        }
    }

    private static Map<String, Object> metadata(Command command, Map<String, Object> more) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        // Like a target, a malformed product ID is not stored.
        if (command.productId() != null) {
            metadata.put("productId", Fields.isId(command.productId()) ? command.productId() : "unknown");
        }
        if (more != null) {
            metadata.putAll(more);
        }
        return metadata;
    }

    private static AuditLogEntry.Builder entry(AuthenticatedActor actor, Command command, String resourceId) {
        return AuditLogEntry.builder()
                .actor(actor)
                .action(command.action())
                .resourceType(command.resourceType())
                .resourceId(resourceId)
                .reason(command.reason());
    }
}
