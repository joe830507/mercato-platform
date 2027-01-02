-- Timestamps have no DEFAULT on purpose: the application always supplies them from its Clock.

CREATE TABLE mercato_cart.carts (
    cart_id    VARCHAR(64)  NOT NULL,
    buyer_id   VARCHAR(128) NOT NULL,
    created_at TIMESTAMPTZ  NOT NULL,
    updated_at TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_carts PRIMARY KEY (cart_id),
    -- One cart per buyer. Concurrent first adds meet here.
    CONSTRAINT uq_carts_buyer UNIQUE (buyer_id)
);

-- Limits on the number of SKUs and on the quantity are settings of the application, not constraints:
-- lowering one must keep existing carts.
CREATE TABLE mercato_cart.cart_items (
    cart_id             VARCHAR(64) NOT NULL,
    sku_id              VARCHAR(64) NOT NULL,
    quantity            INTEGER     NOT NULL,
    added_price_minor   BIGINT      NOT NULL,
    added_currency      VARCHAR(3)  NOT NULL,
    added_price_version BIGINT      NOT NULL,
    created_at          TIMESTAMPTZ NOT NULL,
    updated_at          TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_cart_items PRIMARY KEY (cart_id, sku_id),
    CONSTRAINT fk_cart_items_cart
        FOREIGN KEY (cart_id) REFERENCES mercato_cart.carts (cart_id) ON DELETE CASCADE,
    CONSTRAINT chk_cart_items_quantity CHECK (quantity > 0),
    CONSTRAINT chk_cart_items_added_price CHECK (added_price_minor > 0),
    CONSTRAINT chk_cart_items_added_price_version CHECK (added_price_version >= 1),
    CONSTRAINT chk_cart_items_added_currency CHECK (added_currency ~ '^[A-Z]{3}$')
);
