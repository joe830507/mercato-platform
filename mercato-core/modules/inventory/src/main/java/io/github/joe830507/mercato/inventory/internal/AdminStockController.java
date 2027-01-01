package io.github.joe830507.mercato.inventory.internal;

import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.inventory.internal.jooq.tables.records.StockMovementRecord;
import io.github.joe830507.mercato.inventory.internal.jooq.tables.records.StockRecord;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/admin/inventory/stocks")
class AdminStockController {

    private static final String READ = "hasAuthority('" + Permissions.INVENTORY_STOCK_READ + "')";
    private final InventoryRepository repository;
    private final AdminStockService service;

    AdminStockController(InventoryRepository repository, AdminStockService service) {
        this.repository = repository;
        this.service = service;
    }

    record Stock(String skuId, int availableQty, int reservedQty, int totalQty, Instant updatedAt) {
        static Stock of(String id, StockRecord row) {
            return row == null ? new Stock(id, 0, 0, 0, null)
                    : new Stock(id, row.getAvailableQty(), row.getReservedQty(),
                            row.getAvailableQty() + row.getReservedQty(), row.getUpdatedAt());
        }
    }

    record StockList(List<Stock> items) {
    }

    @GetMapping
    @PreAuthorize(READ)
    StockList list(@RequestParam(required = false) String skuIds) {
        Set<String> ids = StockInput.skuIds(skuIds);
        Map<String, StockRecord> rows = repository.stocks(ids);
        return new StockList(ids.stream().map(id -> Stock.of(id, rows.get(id))).toList());
    }

    @GetMapping("/{skuId}")
    @PreAuthorize(READ)
    Stock get(@PathVariable String skuId) {
        if (!StockInput.ID.matcher(skuId).matches()) {
            throw StockProblem.missingSku();
        }
        StockRecord row = repository.stocks(Set.of(skuId)).get(skuId);
        if (row == null) {
            service.requireSku(skuId);
        }
        return Stock.of(skuId, row);
    }

    record Movement(String movementId, String movementType, int availableDelta, int availableBefore,
                    int availableAfter, int reservedDelta, int reservedBefore, int reservedAfter,
                    String checkoutId, String adjustmentId, String reason, String actorId,
                    String correlationId, Instant occurredAt) {
        static Movement of(StockMovementRecord row) {
            return new Movement(row.getMovementId().toString(), row.getMovementType(), row.getAvailableDelta(),
                    row.getAvailableBefore(), row.getAvailableAfter(), row.getReservedDelta(), row.getReservedBefore(),
                    row.getReservedAfter(), row.getCheckoutId(), row.getAdjustmentId(), row.getReason(),
                    row.getActorId(), row.getCorrelationId(), row.getOccurredAt());
        }
    }

    record MovementPage(List<Movement> items, String nextCursor, boolean hasMore) {
    }

    @GetMapping("/{skuId}/movements")
    @PreAuthorize(READ)
    MovementPage movements(@PathVariable String skuId, @RequestParam(required = false) String size,
                           @RequestParam(required = false) String cursor) {
        int limit = StockInput.size(size);
        Long last = StockInput.position(skuId, cursor);
        service.requireSku(skuId);
        var rows = repository.movements(skuId, last, limit + 1);
        boolean more = rows.size() > limit;
        String next = more ? StockInput.cursor(skuId, rows.get(limit - 1).getMovementId()) : null;
        return new MovementPage(rows.stream().limit(limit).map(Movement::of).toList(), next, more);
    }

    @PostMapping("/{skuId}/adjustments")
    @PreAuthorize("hasAuthority('" + Permissions.INVENTORY_STOCK_ADJUST + "')")
    AdminStockService.Adjustment adjust(@PathVariable String skuId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @RequestBody JsonNode body) {
        return service.adjust(skuId, StockInput.request(key, body));
    }
}
