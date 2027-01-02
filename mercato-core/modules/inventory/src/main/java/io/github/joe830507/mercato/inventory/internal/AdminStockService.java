package io.github.joe830507.mercato.inventory.internal;

import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.SkuSnapshot;
import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.inventory.api.StockAdjustment;
import io.github.joe830507.mercato.inventory.internal.StockInput.Request;
import io.github.joe830507.mercato.inventory.internal.jooq.tables.records.StockMovementRecord;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class AdminStockService {

    private static final Logger log = LoggerFactory.getLogger(AdminStockService.class);
    private final InventoryService inventory;
    private final CatalogModuleApi catalog;
    private final ActorContext actors;
    private final AuditLogWriter audit;
    private final Counter auditWriteFailed;
    private final TransactionTemplate transaction;

    AdminStockService(InventoryService inventory, CatalogModuleApi catalog, ActorContext actors,
                      AuditLogWriter audit, PlatformTransactionManager manager, MeterRegistry meterRegistry) {
        this.inventory = inventory;
        this.catalog = catalog;
        this.actors = actors;
        this.audit = audit;
        this.auditWriteFailed = meterRegistry.counter("mercato_audit_write_failed_total");
        this.transaction = new TransactionTemplate(manager);
    }

    SkuSnapshot requireSku(String id) {
        if (!StockInput.ID.matcher(id).matches()) {
            throw StockProblem.missingSku();
        }
        return catalog.findSkus(List.of(id)).stream().findFirst().orElseThrow(StockProblem::missingSku).sku();
    }

    record Adjustment(String adjustmentId, String movementId, String skuId, int delta, int availableBefore,
                      int availableAfter, int reservedQty, String reason, String actorId, Instant occurredAt) {
        static Adjustment of(StockMovementRecord row) {
            return new Adjustment(row.getAdjustmentId(), row.getMovementId().toString(), row.getSkuId(),
                    row.getAvailableDelta(), row.getAvailableBefore(), row.getAvailableAfter(), row.getReservedAfter(),
                    row.getReason(), row.getActorId(), row.getOccurredAt());
        }
    }

    Adjustment adjust(String id, Request request) {
        AuthenticatedActor actor = actors.requireStaff();
        AuditLogEntry.Builder entry = AuditLogEntry.builder().actor(actor).action("STOCK_ADJUST")
                .resourceType("stock").resourceId(StockInput.ID.matcher(id).matches() ? id : "unknown")
                .reason(request.reason());
        try {
            return transaction.execute(tx -> apply(id, request, actor, entry));
        } catch (StockProblem rejected) {
            // The outer transaction has ended. IAM persists DENIED in REQUIRES_NEW.
            try {
                audit.recordDenied(entry.metadata(Map.of("delta", request.delta(), "adjustmentId", request.key(),
                        "code", rejected.code)).build());
            } catch (RuntimeException failure) {
                auditWriteFailed.increment();
                log.error("AUDIT_WRITE_FAILURE: STOCK_ADJUST denied (correlation_id={})", actor.correlationId(), failure);
            }
            throw rejected;
        }
    }

    private Adjustment apply(String id, Request request, AuthenticatedActor actor, AuditLogEntry.Builder entry) {
        String seller = requireSku(id).sellerId();
        var result = inventory.adjust(new StockAdjustment(request.key(), seller, id, request.delta(),
                request.reason(), actor.accountId(), actor.correlationId()));
        return switch (result.outcome()) {
            case APPLIED -> {
                Adjustment change = Adjustment.of(result.movement().orElseThrow());
                audit.recordSuccess(entry
                        .beforeState(Map.of("availableQty", change.availableBefore(), "reservedQty", change.reservedQty()))
                        .afterState(Map.of("availableQty", change.availableAfter(), "reservedQty", change.reservedQty()))
                        .metadata(Map.of("delta", request.delta(), "adjustmentId", request.key(),
                                "movementId", change.movementId())).build());
                yield change;
            }
            case ALREADY_APPLIED -> Adjustment.of(result.movement().orElseThrow());
            case ID_REUSED -> throw new StockProblem(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_CONFLICT",
                    "Adjustment ID already used for different content", Map.of());
            case INSUFFICIENT_STOCK -> throw new StockProblem(HttpStatus.CONFLICT, "INSUFFICIENT_STOCK",
                    "Insufficient available stock", Map.of("availableQty", result.refusedStock().availableQty()));
            case STOCK_LIMIT_EXCEEDED -> {
                var stock = result.refusedStock();
                throw new StockProblem(HttpStatus.CONFLICT, "STOCK_LIMIT_EXCEEDED", "Total stock limit exceeded",
                        Map.of("totalQty", (long) stock.availableQty() + stock.reservedQty(),
                                "limit", InventoryRepository.MAX_TOTAL_QTY));
            }
            case SELLER_MISMATCH -> throw new IllegalStateException("Inventory and catalog sellers differ");
        };
    }
}
