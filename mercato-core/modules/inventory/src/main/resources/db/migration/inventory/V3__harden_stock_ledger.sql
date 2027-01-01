-- The movement table is rewritten below, so nobody may add movements or change stock meanwhile.
LOCK TABLE mercato_inventory.stock, mercato_inventory.reservation, mercato_inventory.stock_movement
    IN ACCESS EXCLUSIVE MODE;

-- 1. Payment deadline: monitoring and the orphan scan only. Inventory never releases because of it.
ALTER TABLE mercato_inventory.reservation ADD COLUMN payment_deadline_at TIMESTAMPTZ;

UPDATE mercato_inventory.reservation
   SET payment_deadline_at = created_at + INTERVAL '15 minutes'
 WHERE status = 'HELD';

ALTER TABLE mercato_inventory.reservation
    ADD CONSTRAINT chk_reservation_deadline
        CHECK (status <> 'HELD' OR payment_deadline_at IS NOT NULL);

CREATE INDEX idx_reservation_held_deadline
    ON mercato_inventory.reservation (payment_deadline_at, checkout_id)
    WHERE status = 'HELD';

-- 2. Upper limit. The cast keeps the sum from overflowing INTEGER.
ALTER TABLE mercato_inventory.stock
    ADD CONSTRAINT chk_stock_total
        CHECK (available_qty::BIGINT + reserved_qty <= 10000000);

-- 3. New ledger columns, nullable until they are backfilled.
ALTER TABLE mercato_inventory.stock_movement
    ADD COLUMN available_before INTEGER,
    ADD COLUMN available_after  INTEGER,
    ADD COLUMN reserved_before  INTEGER,
    ADD COLUMN reserved_after   INTEGER,
    ADD COLUMN actor_id         VARCHAR(128),
    ADD COLUMN correlation_id   VARCHAR(128),
    ALTER COLUMN reason TYPE VARCHAR(500);

-- 4. Backfill: running totals per SKU in ledger order.
WITH running AS (
    SELECT movement_id,
           SUM(available_delta) OVER w AS available_after,
           SUM(reserved_delta)  OVER w AS reserved_after
      FROM mercato_inventory.stock_movement
    WINDOW w AS (PARTITION BY sku_id ORDER BY movement_id
                 ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW)
)
UPDATE mercato_inventory.stock_movement m
   SET available_before = r.available_after - m.available_delta,
       available_after  = r.available_after,
       reserved_before  = r.reserved_after - m.reserved_delta,
       reserved_after   = r.reserved_after,
       actor_id         = CASE WHEN m.movement_type = 'ADJUST' THEN 'UNKNOWN' ELSE 'SYSTEM' END
  FROM running r
 WHERE r.movement_id = m.movement_id;

-- 5. Stop, and roll everything back, if the ledger does not add up to the stock.
DO $$
DECLARE
    mismatched BIGINT;
BEGIN
    SELECT count(*) INTO mismatched
      FROM mercato_inventory.stock s
      LEFT JOIN LATERAL (
               SELECT m.available_after, m.reserved_after
                 FROM mercato_inventory.stock_movement m
                WHERE m.sku_id = s.sku_id
                ORDER BY m.movement_id DESC
                LIMIT 1
           ) latest ON TRUE
     WHERE s.available_qty <> COALESCE(latest.available_after, 0)
        OR s.reserved_qty <> COALESCE(latest.reserved_after, 0);
    IF mismatched > 0 THEN
        RAISE EXCEPTION 'stock_movement does not add up to stock for % SKU(s)', mismatched;
    END IF;
END;
$$;

-- 6. Constraints, only now that every row has values.
ALTER TABLE mercato_inventory.stock_movement
    ALTER COLUMN available_before SET NOT NULL,
    ALTER COLUMN available_after  SET NOT NULL,
    ALTER COLUMN reserved_before  SET NOT NULL,
    ALTER COLUMN reserved_after   SET NOT NULL,
    ALTER COLUMN actor_id         SET NOT NULL,
    ADD CONSTRAINT chk_stock_movement_balance CHECK (
        available_before::BIGINT + available_delta = available_after
        AND reserved_before::BIGINT + reserved_delta = reserved_after
    ),
    ADD CONSTRAINT chk_stock_movement_reason CHECK (movement_type <> 'ADJUST' OR reason IS NOT NULL);

-- 7. Append-only from here on. Same pattern as mercato_iam.audit_logs: TRUNCATE needs its own
--    statement trigger. This does not stop the table owner or a superuser.
CREATE FUNCTION mercato_inventory.prevent_stock_movement_mutation()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION 'mercato_inventory.stock_movement is append-only; % is not permitted', TG_OP;
END;
$$;

CREATE TRIGGER trg_stock_movement_prevent_mutation
    BEFORE UPDATE OR DELETE ON mercato_inventory.stock_movement
    FOR EACH ROW
    EXECUTE FUNCTION mercato_inventory.prevent_stock_movement_mutation();

CREATE TRIGGER trg_stock_movement_prevent_truncate
    BEFORE TRUNCATE ON mercato_inventory.stock_movement
    FOR EACH STATEMENT
    EXECUTE FUNCTION mercato_inventory.prevent_stock_movement_mutation();
