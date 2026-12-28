-- Timestamps have no DEFAULT on purpose: the application always supplies them from its Clock.
-- Identifiers use COLLATE "C" so paging by ID does not depend on the server's locale.

-- path lists every ancestor from the root down to the category itself. Categories cannot be moved,
-- so it is written once.
CREATE TABLE mercato_catalog.category (
    category_id VARCHAR(64) COLLATE "C" NOT NULL,
    parent_id   VARCHAR(64) COLLATE "C",
    name        VARCHAR(100) NOT NULL,
    path        TEXT[]       NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_category PRIMARY KEY (category_id),
    CONSTRAINT fk_category_parent FOREIGN KEY (parent_id) REFERENCES mercato_catalog.category (category_id),
    CONSTRAINT chk_category_path CHECK (path[cardinality(path)] = category_id)
);

-- version increases by one with every change to the product or any of its SKUs, and is the
-- aggregateVersion of the event written in the same transaction.
CREATE TABLE mercato_catalog.product (
    product_id  VARCHAR(64) COLLATE "C" NOT NULL,
    category_id VARCHAR(64) COLLATE "C" NOT NULL,
    title       VARCHAR(200) NOT NULL,
    description TEXT         NOT NULL,
    status      VARCHAR(16)  NOT NULL,
    version     BIGINT       NOT NULL,
    listed_at   TIMESTAMPTZ,
    created_at  TIMESTAMPTZ  NOT NULL,
    updated_at  TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_product PRIMARY KEY (product_id),
    CONSTRAINT fk_product_category FOREIGN KEY (category_id) REFERENCES mercato_catalog.category (category_id),
    CONSTRAINT chk_product_status CHECK (status IN ('DRAFT', 'ACTIVE', 'INACTIVE')),
    CONSTRAINT chk_product_version CHECK (version >= 1),
    CONSTRAINT chk_product_listed_at CHECK ((status = 'DRAFT') = (listed_at IS NULL))
);

CREATE INDEX idx_product_category ON mercato_catalog.product (category_id);

CREATE TABLE mercato_catalog.sku (
    sku_id        VARCHAR(64) COLLATE "C" NOT NULL,
    product_id    VARCHAR(64) COLLATE "C" NOT NULL,
    position      INTEGER      NOT NULL,
    seller_id     VARCHAR(64)  NOT NULL,
    spec_name     VARCHAR(200) NOT NULL,
    status        VARCHAR(16)  NOT NULL,
    price_minor   BIGINT       NOT NULL,
    currency      VARCHAR(3)   NOT NULL,
    price_version BIGINT       NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL,
    updated_at    TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_sku PRIMARY KEY (sku_id),
    CONSTRAINT fk_sku_product FOREIGN KEY (product_id) REFERENCES mercato_catalog.product (product_id),
    CONSTRAINT uq_sku_position UNIQUE (product_id, position),
    CONSTRAINT chk_sku_status CHECK (status IN ('ACTIVE', 'INACTIVE')),
    CONSTRAINT chk_sku_price CHECK (price_minor > 0),
    CONSTRAINT chk_sku_price_version CHECK (price_version >= 1),
    -- P0 sells in TWD only, in whole dollars (1 TWD = 100 minor units).
    CONSTRAINT chk_sku_currency CHECK (currency = 'TWD' AND price_minor % 100 = 0)
);
