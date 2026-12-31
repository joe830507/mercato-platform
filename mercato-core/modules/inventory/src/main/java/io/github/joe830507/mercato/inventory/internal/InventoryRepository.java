package io.github.joe830507.mercato.inventory.internal;

import static io.github.joe830507.mercato.inventory.internal.jooq.Tables.STOCK;

import io.github.joe830507.mercato.inventory.api.ReservationLine;
import io.github.joe830507.mercato.inventory.api.ReservationStatus;
import io.github.joe830507.mercato.inventory.api.StockAdjustment;
import io.github.joe830507.mercato.inventory.api.StockLevel;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for the {@code mercato_inventory} schema. Callers own transactions, ordering and time. */
@Repository
class InventoryRepository {

    private final JdbcClient jdbc;

    private final DSLContext dsl;

    InventoryRepository(JdbcClient jdbc, DSLContext dsl) {
        this.jdbc = jdbc;
        this.dsl = dsl;
    }

    /**
     * Applies both deltas in one statement, only if available stock stays non-negative. PostgreSQL
     * re-evaluates the condition after waiting for the row lock, which is what prevents overselling.
     *
     * @return the SKU's seller, or empty if stock is short or the SKU does not exist
     */
    Optional<String> changeStock(String skuId, int availableDelta, int reservedDelta, OffsetDateTime now) {
        return jdbc.sql("""
                        UPDATE mercato_inventory.stock
                           SET available_qty = available_qty + :availableDelta,
                               reserved_qty = reserved_qty + :reservedDelta,
                               updated_at = :now
                         WHERE sku_id = :skuId
                           AND available_qty + :availableDelta >= 0
                        RETURNING seller_id
                        """)
                .param("availableDelta", availableDelta)
                .param("reservedDelta", reservedDelta)
                .param("now", now)
                .param("skuId", skuId)
                .query(String.class)
                .optional();
    }

    void insertStockIfAbsent(String skuId, String sellerId, OffsetDateTime now) {
        jdbc.sql("""
                        INSERT INTO mercato_inventory.stock
                            (sku_id, seller_id, available_qty, reserved_qty, created_at, updated_at)
                        VALUES (:skuId, :sellerId, 0, 0, :now, :now)
                        ON CONFLICT (sku_id) DO NOTHING
                        """)
                .param("skuId", skuId)
                .param("sellerId", sellerId)
                .param("now", now)
                .update();
    }

    Optional<StockLevel> findStock(String skuId) {
        return jdbc.sql("""
                        SELECT sku_id, seller_id, available_qty, reserved_qty
                          FROM mercato_inventory.stock
                         WHERE sku_id = :skuId
                        """)
                .param("skuId", skuId)
                .query((rs, row) -> new StockLevel(
                        rs.getString("sku_id"),
                        rs.getString("seller_id"),
                        rs.getInt("available_qty"),
                        rs.getInt("reserved_qty")))
                .optional();
    }

    /** One array parameter, so that the statement is the same for any number of SKUs. */
    Set<String> findInStockSkuIds(String[] skuIds) {
        return dsl.select(STOCK.SKU_ID)
                .from(STOCK)
                .where(STOCK.SKU_ID.eq(DSL.any(skuIds)))
                .and(STOCK.AVAILABLE_QTY.gt(0))
                .fetchSet(STOCK.SKU_ID);
    }

    /** Waits for a concurrent insert of the same checkout to finish; false means the row exists. */
    boolean insertReservationIfAbsent(String checkoutId, ReservationStatus status, OffsetDateTime now) {
        return jdbc.sql("""
                        INSERT INTO mercato_inventory.reservation (checkout_id, status, created_at, updated_at)
                        VALUES (:checkoutId, :status, :now, :now)
                        ON CONFLICT (checkout_id) DO NOTHING
                        """)
                .param("checkoutId", checkoutId)
                .param("status", status.name())
                .param("now", now)
                .update() == 1;
    }

    Optional<ReservationStatus> lockReservation(String checkoutId) {
        return jdbc.sql("""
                        SELECT status
                          FROM mercato_inventory.reservation
                         WHERE checkout_id = :checkoutId
                           FOR UPDATE
                        """)
                .param("checkoutId", checkoutId)
                .query(String.class)
                .optional()
                .map(ReservationStatus::valueOf);
    }

    Optional<ReservationStatus> findReservationStatus(String checkoutId) {
        return jdbc.sql("""
                        SELECT status
                          FROM mercato_inventory.reservation
                         WHERE checkout_id = :checkoutId
                        """)
                .param("checkoutId", checkoutId)
                .query(String.class)
                .optional()
                .map(ReservationStatus::valueOf);
    }

    void updateReservationStatus(String checkoutId, ReservationStatus status, OffsetDateTime now) {
        jdbc.sql("""
                        UPDATE mercato_inventory.reservation
                           SET status = :status, updated_at = :now
                         WHERE checkout_id = :checkoutId
                        """)
                .param("status", status.name())
                .param("now", now)
                .param("checkoutId", checkoutId)
                .update();
    }

    void insertLine(String checkoutId, ReservationLine line, String sellerId) {
        jdbc.sql("""
                        INSERT INTO mercato_inventory.reservation_line (checkout_id, sku_id, seller_id, quantity)
                        VALUES (:checkoutId, :skuId, :sellerId, :quantity)
                        """)
                .param("checkoutId", checkoutId)
                .param("skuId", line.skuId())
                .param("sellerId", sellerId)
                .param("quantity", line.quantity())
                .update();
    }

    /** Unordered: database collation may differ from the lock order used by the service. */
    List<ReservationLine> findLines(String checkoutId) {
        return jdbc.sql("""
                        SELECT sku_id, quantity
                          FROM mercato_inventory.reservation_line
                         WHERE checkout_id = :checkoutId
                        """)
                .param("checkoutId", checkoutId)
                .query((rs, row) -> new ReservationLine(rs.getString("sku_id"), rs.getInt("quantity")))
                .list();
    }

    void insertCheckoutMovement(
            MovementType type,
            String checkoutId,
            String skuId,
            String sellerId,
            int availableDelta,
            int reservedDelta,
            OffsetDateTime now
    ) {
        jdbc.sql("""
                        INSERT INTO mercato_inventory.stock_movement
                            (sku_id, seller_id, movement_type, checkout_id,
                             available_delta, reserved_delta, occurred_at)
                        VALUES (:skuId, :sellerId, :type, :checkoutId, :availableDelta, :reservedDelta, :now)
                        """)
                .param("skuId", skuId)
                .param("sellerId", sellerId)
                .param("type", type.name())
                .param("checkoutId", checkoutId)
                .param("availableDelta", availableDelta)
                .param("reservedDelta", reservedDelta)
                .param("now", now)
                .update();
    }

    /** Returns false if the adjustment ID was used before. */
    boolean insertAdjustmentIfAbsent(StockAdjustment adjustment, OffsetDateTime now) {
        return jdbc.sql("""
                        INSERT INTO mercato_inventory.stock_movement
                            (sku_id, seller_id, movement_type, adjustment_id,
                             available_delta, reserved_delta, reason, occurred_at)
                        VALUES (:skuId, :sellerId, 'ADJUST', :adjustmentId, :delta, 0, :reason, :now)
                        ON CONFLICT (adjustment_id) DO NOTHING
                        """)
                .param("skuId", adjustment.skuId())
                .param("sellerId", adjustment.sellerId())
                .param("adjustmentId", adjustment.adjustmentId())
                .param("delta", adjustment.quantityDelta())
                .param("reason", adjustment.reason())
                .param("now", now)
                .update() == 1;
    }

    Optional<StockAdjustment> findAdjustment(String adjustmentId) {
        return jdbc.sql("""
                        SELECT adjustment_id, seller_id, sku_id, available_delta, reason
                          FROM mercato_inventory.stock_movement
                         WHERE adjustment_id = :adjustmentId
                        """)
                .param("adjustmentId", adjustmentId)
                .query((rs, row) -> new StockAdjustment(
                        rs.getString("adjustment_id"),
                        rs.getString("seller_id"),
                        rs.getString("sku_id"),
                        rs.getInt("available_delta"),
                        rs.getString("reason")))
                .optional();
    }
}
