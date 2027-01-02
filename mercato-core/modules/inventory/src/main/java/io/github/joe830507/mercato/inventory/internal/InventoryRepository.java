package io.github.joe830507.mercato.inventory.internal;

import static io.github.joe830507.mercato.inventory.internal.jooq.Tables.RESERVATION;
import static io.github.joe830507.mercato.inventory.internal.jooq.Tables.STOCK;
import static io.github.joe830507.mercato.inventory.internal.jooq.Tables.STOCK_MOVEMENT;

import io.github.joe830507.mercato.inventory.api.ReservationLine;
import io.github.joe830507.mercato.inventory.api.ReservationStatus;
import io.github.joe830507.mercato.inventory.api.StockAdjustment;
import io.github.joe830507.mercato.inventory.api.StockLevel;
import io.github.joe830507.mercato.inventory.internal.jooq.tables.records.StockMovementRecord;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.InsertSetMoreStep;
import org.jooq.impl.DSL;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for the {@code mercato_inventory} schema. Callers own transactions, ordering and time. */
@Repository
class InventoryRepository {

    /** Upper limit of available plus reserved stock of one SKU, also enforced by {@code chk_stock_total}. */
    static final long MAX_TOTAL_QTY = 10_000_000;

    /** Actor of every movement that no employee made. */
    private static final String SYSTEM_ACTOR = "SYSTEM";

    private final JdbcClient jdbc;

    private final DSLContext dsl;

    InventoryRepository(JdbcClient jdbc, DSLContext dsl) {
        this.jdbc = jdbc;
        this.dsl = dsl;
    }

    /** What a stock row looks like right after a change. */
    record StockChange(String sellerId, int availableAfter, int reservedAfter) {
    }

    /**
     * Bounds every wait of the surrounding transaction, until it ends: one lock, one statement, and
     * the transaction as a whole. PostgreSQL drops the connection when the last one expires.
     */
    void limitWaits() {
        dsl.fetch("""
                SELECT set_config('lock_timeout', '3s', true),
                       set_config('statement_timeout', '5s', true),
                       set_config('transaction_timeout', '10s', true)
                """);
    }

    /**
     * Applies both deltas in one statement, only if available stock stays non-negative and the total
     * within its limit. PostgreSQL re-evaluates the condition after waiting for the row lock, which is
     * what prevents overselling. The sums are {@code BIGINT}, so no delta can overflow them.
     *
     * @return empty if a limit would be broken or the SKU does not exist
     */
    Optional<StockChange> changeStock(String skuId, int availableDelta, int reservedDelta, Instant now) {
        Field<Long> available = STOCK.AVAILABLE_QTY.cast(Long.class).plus(availableDelta);
        return dsl.update(STOCK)
                .set(STOCK.AVAILABLE_QTY, STOCK.AVAILABLE_QTY.plus(availableDelta))
                .set(STOCK.RESERVED_QTY, STOCK.RESERVED_QTY.plus(reservedDelta))
                .set(STOCK.UPDATED_AT, now)
                .where(STOCK.SKU_ID.eq(skuId))
                .and(available.ge(0L))
                .and(available.plus(STOCK.RESERVED_QTY).plus(reservedDelta).le(MAX_TOTAL_QTY))
                .returningResult(STOCK.SELLER_ID, STOCK.AVAILABLE_QTY, STOCK.RESERVED_QTY)
                .fetchOptional(row -> new StockChange(row.value1(), row.value2(), row.value3()));
    }

    /** Locks the stock row until the transaction ends and returns the quantities used for refusal details. */
    Optional<StockLevel> lockStock(String skuId) {
        return dsl.select(STOCK.SKU_ID, STOCK.SELLER_ID, STOCK.AVAILABLE_QTY, STOCK.RESERVED_QTY, STOCK.UPDATED_AT)
                .from(STOCK)
                .where(STOCK.SKU_ID.eq(skuId))
                .forUpdate()
                .fetchOptional(org.jooq.Records.mapping(StockLevel::new));
    }

    void insertStockIfAbsent(String skuId, String sellerId, Instant now) {
        jdbc.sql("""
                        INSERT INTO mercato_inventory.stock
                            (sku_id, seller_id, available_qty, reserved_qty, created_at, updated_at)
                        VALUES (:skuId, :sellerId, 0, 0, :now, :now)
                        ON CONFLICT (sku_id) DO NOTHING
                        """)
                .param("skuId", skuId)
                .param("sellerId", sellerId)
                .param("now", now.atOffset(ZoneOffset.UTC))
                .update();
    }

    /** jOOQ preserves query order in the map, also used for admin lookups by SKU. */
    Map<String, StockLevel> stocks(Collection<String> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        return dsl.select(STOCK.SKU_ID, STOCK.SELLER_ID, STOCK.AVAILABLE_QTY, STOCK.RESERVED_QTY, STOCK.UPDATED_AT)
                .from(STOCK)
                .where(STOCK.SKU_ID.eq(DSL.any(ids.toArray(String[]::new))))
                .orderBy(STOCK.SKU_ID)
                .fetchMap(STOCK.SKU_ID, org.jooq.Records.mapping(StockLevel::new));
    }

    List<StockMovementRecord> movements(String skuId, Long last, int limit) {
        return dsl.selectFrom(STOCK_MOVEMENT)
                .where(STOCK_MOVEMENT.SKU_ID.eq(skuId))
                .and(last == null ? DSL.noCondition() : STOCK_MOVEMENT.MOVEMENT_ID.lt(last))
                .orderBy(STOCK_MOVEMENT.MOVEMENT_ID.desc())
                .limit(limit)
                .fetch();
    }

    /** One array parameter, so that the statement is the same for any number of SKUs. */
    Set<String> findInStockSkuIds(String[] skuIds) {
        return dsl.select(STOCK.SKU_ID)
                .from(STOCK)
                .where(STOCK.SKU_ID.eq(DSL.any(skuIds)))
                .and(STOCK.AVAILABLE_QTY.gt(0))
                .fetchSet(STOCK.SKU_ID);
    }

    /**
     * Waits for a concurrent insert of the same checkout to finish; false means the row exists.
     *
     * @param paymentDeadlineAt required for {@code HELD}, {@code null} for the empty records
     */
    boolean insertReservationIfAbsent(
            String checkoutId, ReservationStatus status, Instant paymentDeadlineAt, Instant now) {
        return dsl.insertInto(RESERVATION)
                .set(RESERVATION.CHECKOUT_ID, checkoutId)
                .set(RESERVATION.STATUS, status.name())
                .set(RESERVATION.PAYMENT_DEADLINE_AT, paymentDeadlineAt)
                .set(RESERVATION.CREATED_AT, now)
                .set(RESERVATION.UPDATED_AT, now)
                .onConflict(RESERVATION.CHECKOUT_ID)
                .doNothing()
                .execute() == 1;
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

    /** Fails, undoing the transaction, if the reservation is not in the expected status. */
    void updateReservationStatus(
            String checkoutId, ReservationStatus expected, ReservationStatus target, Instant now) {
        int updated = dsl.update(RESERVATION)
                .set(RESERVATION.STATUS, target.name())
                .set(RESERVATION.UPDATED_AT, now)
                .where(RESERVATION.CHECKOUT_ID.eq(checkoutId))
                .and(RESERVATION.STATUS.eq(expected.name()))
                .execute();
        if (updated != 1) {
            throw new IllegalStateException("Reservation " + checkoutId + " is no longer " + expected);
        }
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
            StockChange change,
            int availableDelta,
            int reservedDelta,
            String correlationId,
            Instant now
    ) {
        movement(type, skuId, change, availableDelta, reservedDelta, now)
                .set(STOCK_MOVEMENT.CHECKOUT_ID, checkoutId)
                .set(STOCK_MOVEMENT.ACTOR_ID, SYSTEM_ACTOR)
                .set(STOCK_MOVEMENT.CORRELATION_ID, correlationId)
                .execute();
    }

    /** Returns the new movement, or empty if the adjustment ID was used before. */
    Optional<StockMovementRecord> insertAdjustmentIfAbsent(
            StockAdjustment adjustment, StockChange change, Instant now) {
        return movement(MovementType.ADJUST, adjustment.skuId(), change, adjustment.quantityDelta(), 0, now)
                .set(STOCK_MOVEMENT.ADJUSTMENT_ID, adjustment.adjustmentId())
                .set(STOCK_MOVEMENT.REASON, adjustment.reason())
                .set(STOCK_MOVEMENT.ACTOR_ID, adjustment.actorId())
                .set(STOCK_MOVEMENT.CORRELATION_ID, adjustment.correlationId())
                .onConflict(STOCK_MOVEMENT.ADJUSTMENT_ID)
                .doNothing()
                .returning()
                .fetchOptional();
    }

    Optional<StockMovementRecord> findAdjustment(String adjustmentId) {
        return dsl.selectFrom(STOCK_MOVEMENT)
                .where(STOCK_MOVEMENT.ADJUSTMENT_ID.eq(adjustmentId))
                .fetchOptional();
    }

    record Overdue(long count, Optional<Instant> oldestDeadline) {
    }

    /** {@code HELD} reservations whose payment deadline is before {@code now}. */
    Overdue findOverdueHeld(Instant now) {
        return dsl.select(DSL.count(), DSL.min(RESERVATION.PAYMENT_DEADLINE_AT))
                .from(RESERVATION)
                .where(RESERVATION.STATUS.eq(ReservationStatus.HELD.name()))
                .and(RESERVATION.PAYMENT_DEADLINE_AT.lt(now))
                .fetchSingle(row -> new Overdue(row.value1(), Optional.ofNullable(row.value2())));
    }

    /** A reservation the orphan scan looks at, and where its next page starts. */
    record OrphanCandidate(Instant paymentDeadlineAt, String checkoutId) {
    }

    /**
     * {@code HELD} reservations created before {@code createdBefore} whose payment deadline is before
     * {@code deadlineBefore}, in deadline and checkout order. Takes no locks.
     *
     * @param after the last row of the previous page, or {@code null} for the first page
     */
    List<OrphanCandidate> findOrphanCandidates(
            Instant createdBefore, Instant deadlineBefore, OrphanCandidate after, int limit) {
        return dsl.select(RESERVATION.PAYMENT_DEADLINE_AT, RESERVATION.CHECKOUT_ID)
                .from(RESERVATION)
                .where(RESERVATION.STATUS.eq(ReservationStatus.HELD.name()))
                .and(RESERVATION.CREATED_AT.lt(createdBefore))
                .and(RESERVATION.PAYMENT_DEADLINE_AT.lt(deadlineBefore))
                .and(after == null
                        ? DSL.noCondition()
                        : DSL.row(RESERVATION.PAYMENT_DEADLINE_AT, RESERVATION.CHECKOUT_ID)
                                .gt(after.paymentDeadlineAt(), after.checkoutId()))
                .orderBy(RESERVATION.PAYMENT_DEADLINE_AT, RESERVATION.CHECKOUT_ID)
                .limit(limit)
                .fetch(row -> new OrphanCandidate(row.value1(), row.value2()));
    }

    /** A SKU whose stock row, ledger sums and {@code HELD} lines differ; sums are null without rows. */
    record StockMismatch(
            String skuId,
            long availableQty,
            Long ledgerAvailable,
            long reservedQty,
            Long ledgerReserved,
            Long held
    ) {
    }

    /** The first query of section 11 of the design. One statement, so it sees one moment, without locks. */
    List<StockMismatch> findStockMismatches() {
        return jdbc.sql("""
                        WITH ledger AS (
                            SELECT sku_id, SUM(available_delta) AS available_sum, SUM(reserved_delta) AS reserved_sum
                              FROM mercato_inventory.stock_movement
                             GROUP BY sku_id
                        ), held AS (
                            SELECT l.sku_id, SUM(l.quantity) AS held_sum
                              FROM mercato_inventory.reservation_line l
                              JOIN mercato_inventory.reservation r USING (checkout_id)
                             WHERE r.status = 'HELD'
                             GROUP BY l.sku_id
                        )
                        SELECT s.sku_id, s.available_qty, g.available_sum, s.reserved_qty, g.reserved_sum, h.held_sum
                          FROM mercato_inventory.stock s
                          LEFT JOIN ledger g USING (sku_id)
                          LEFT JOIN held h USING (sku_id)
                         WHERE s.available_qty <> COALESCE(g.available_sum, 0)
                            OR s.reserved_qty <> COALESCE(g.reserved_sum, 0)
                            OR s.reserved_qty <> COALESCE(h.held_sum, 0)
                         ORDER BY s.sku_id
                        """)
                .query((rs, row) -> new StockMismatch(
                        rs.getString("sku_id"),
                        rs.getLong("available_qty"),
                        rs.getObject("available_sum", Long.class),
                        rs.getLong("reserved_qty"),
                        rs.getObject("reserved_sum", Long.class),
                        rs.getObject("held_sum", Long.class)))
                .list();
    }

    /** A movement whose quantities before do not continue from the SKU's previous movement. */
    record LedgerBreak(
            String skuId,
            long movementId,
            long availableBefore,
            long previousAvailable,
            long reservedBefore,
            long previousReserved
    ) {
    }

    /** The second query of section 11 of the design, reduced to the first break of each SKU. */
    List<LedgerBreak> findLedgerBreaks() {
        return jdbc.sql("""
                        SELECT DISTINCT ON (sku_id)
                               sku_id, movement_id, available_before, previous_available,
                               reserved_before, previous_reserved
                          FROM (
                                SELECT sku_id, movement_id, available_before, reserved_before,
                                       LAG(available_after, 1, 0) OVER w AS previous_available,
                                       LAG(reserved_after, 1, 0)  OVER w AS previous_reserved
                                  FROM mercato_inventory.stock_movement
                                WINDOW w AS (PARTITION BY sku_id ORDER BY movement_id)
                               ) chain
                         WHERE available_before <> previous_available
                            OR reserved_before <> previous_reserved
                         ORDER BY sku_id, movement_id
                        """)
                .query((rs, row) -> new LedgerBreak(
                        rs.getString("sku_id"),
                        rs.getLong("movement_id"),
                        rs.getLong("available_before"),
                        rs.getLong("previous_available"),
                        rs.getLong("reserved_before"),
                        rs.getLong("previous_reserved")))
                .list();
    }

    private InsertSetMoreStep<StockMovementRecord> movement(
            MovementType type,
            String skuId,
            StockChange change,
            int availableDelta,
            int reservedDelta,
            Instant now
    ) {
        return dsl.insertInto(STOCK_MOVEMENT)
                .set(STOCK_MOVEMENT.SKU_ID, skuId)
                .set(STOCK_MOVEMENT.SELLER_ID, change.sellerId())
                .set(STOCK_MOVEMENT.MOVEMENT_TYPE, type.name())
                .set(STOCK_MOVEMENT.AVAILABLE_DELTA, availableDelta)
                .set(STOCK_MOVEMENT.RESERVED_DELTA, reservedDelta)
                .set(STOCK_MOVEMENT.AVAILABLE_BEFORE, change.availableAfter() - availableDelta)
                .set(STOCK_MOVEMENT.AVAILABLE_AFTER, change.availableAfter())
                .set(STOCK_MOVEMENT.RESERVED_BEFORE, change.reservedAfter() - reservedDelta)
                .set(STOCK_MOVEMENT.RESERVED_AFTER, change.reservedAfter())
                .set(STOCK_MOVEMENT.OCCURRED_AT, now);
    }
}
