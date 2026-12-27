-- Timestamps have no DEFAULT on purpose: the application always supplies them from its Clock.

CREATE TABLE mercato_inventory.stock (
    sku_id        VARCHAR(64) NOT NULL,
    seller_id     VARCHAR(64) NOT NULL,
    available_qty INTEGER     NOT NULL,
    reserved_qty  INTEGER     NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL,
    updated_at    TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_stock PRIMARY KEY (sku_id),
    CONSTRAINT chk_stock_available CHECK (available_qty >= 0),
    CONSTRAINT chk_stock_reserved CHECK (reserved_qty >= 0)
);

-- One row per checkout. A checkout may span sellers (P2), so seller_id lives on the lines.
-- A row without lines is a tombstone: Release/CancelRestock arrived before any reservation.
CREATE TABLE mercato_inventory.reservation (
    checkout_id VARCHAR(64) NOT NULL,
    status      VARCHAR(24) NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL,
    updated_at  TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_reservation PRIMARY KEY (checkout_id),
    CONSTRAINT chk_reservation_status
        CHECK (status IN ('HELD', 'COMMITTED', 'RELEASED', 'CANCELLED_RESTOCKED'))
);

CREATE TABLE mercato_inventory.reservation_line (
    checkout_id VARCHAR(64) NOT NULL,
    sku_id      VARCHAR(64) NOT NULL,
    seller_id   VARCHAR(64) NOT NULL,
    quantity    INTEGER     NOT NULL,

    CONSTRAINT pk_reservation_line PRIMARY KEY (checkout_id, sku_id),
    CONSTRAINT fk_reservation_line_reservation
        FOREIGN KEY (checkout_id) REFERENCES mercato_inventory.reservation (checkout_id),
    CONSTRAINT fk_reservation_line_stock
        FOREIGN KEY (sku_id) REFERENCES mercato_inventory.stock (sku_id),
    CONSTRAINT chk_reservation_line_quantity CHECK (quantity > 0)
);

CREATE INDEX idx_reservation_line_sku ON mercato_inventory.reservation_line (sku_id);

-- Append-only ledger: per SKU, the deltas always sum to the current stock row.
CREATE TABLE mercato_inventory.stock_movement (
    movement_id     BIGINT GENERATED ALWAYS AS IDENTITY,
    sku_id          VARCHAR(64)  NOT NULL,
    seller_id       VARCHAR(64)  NOT NULL,
    movement_type   VARCHAR(24)  NOT NULL,
    checkout_id     VARCHAR(64),
    adjustment_id   VARCHAR(64),
    available_delta INTEGER      NOT NULL,
    reserved_delta  INTEGER      NOT NULL,
    reason          VARCHAR(256),
    occurred_at     TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_stock_movement PRIMARY KEY (movement_id),
    CONSTRAINT fk_stock_movement_stock
        FOREIGN KEY (sku_id) REFERENCES mercato_inventory.stock (sku_id),
    CONSTRAINT chk_stock_movement_type
        CHECK (movement_type IN ('ADJUST', 'RESERVE', 'COMMIT', 'RELEASE', 'REACQUIRE', 'CANCEL_RESTOCK')),
    CONSTRAINT chk_stock_movement_reference CHECK (
        (movement_type = 'ADJUST' AND adjustment_id IS NOT NULL AND checkout_id IS NULL)
        OR (movement_type <> 'ADJUST' AND checkout_id IS NOT NULL AND adjustment_id IS NULL)
    ),
    -- Each transition happens at most once per checkout and SKU; also backstops idempotency.
    CONSTRAINT uq_stock_movement_checkout UNIQUE (checkout_id, sku_id, movement_type),
    CONSTRAINT uq_stock_movement_adjustment UNIQUE (adjustment_id)
);

CREATE INDEX idx_stock_movement_sku ON mercato_inventory.stock_movement (sku_id, movement_id);
