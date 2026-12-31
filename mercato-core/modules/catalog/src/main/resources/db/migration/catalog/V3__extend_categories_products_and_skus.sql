-- Existing rows are never backfilled: there is no production environment yet, and a development
-- database can be recreated. The whole migration runs in one transaction, so nothing changes here.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM mercato_catalog.category)
       OR EXISTS (SELECT 1 FROM mercato_catalog.product)
       OR EXISTS (SELECT 1 FROM mercato_catalog.sku) THEN
        RAISE EXCEPTION 'mercato_catalog is not empty: reset the development database, then retry';
    END IF;
END $$;

-- name_key is computed by the application, so it does not depend on the server's locale.
ALTER TABLE mercato_catalog.category
    ADD COLUMN name_key   TEXT        NOT NULL,
    ADD COLUMN version    BIGINT      NOT NULL,
    ADD COLUMN updated_at TIMESTAMPTZ NOT NULL,
    ADD CONSTRAINT uq_category_parent_name UNIQUE NULLS NOT DISTINCT (parent_id, name_key),
    ADD CONSTRAINT chk_category_depth CHECK (cardinality(path) BETWEEN 1 AND 3),
    ADD CONSTRAINT chk_category_version CHECK (version >= 1),
    ADD CONSTRAINT chk_category_path_parent CHECK (path[cardinality(path) - 1] IS NOT DISTINCT FROM parent_id);

ALTER TABLE mercato_catalog.product
    ADD COLUMN seller_id VARCHAR(64) COLLATE "C" NOT NULL,
    ADD COLUMN brand     VARCHAR(100),
    DROP CONSTRAINT chk_product_status,
    DROP CONSTRAINT chk_product_listed_at,
    ADD CONSTRAINT chk_product_status CHECK (status IN ('DRAFT', 'ACTIVE', 'INACTIVE', 'ARCHIVED')),
    ADD CONSTRAINT chk_product_listed_at
        CHECK (status = 'ARCHIVED' OR (status = 'DRAFT') = (listed_at IS NULL)),
    ADD CONSTRAINT uq_product_id_seller UNIQUE (product_id, seller_id);

DROP INDEX mercato_catalog.idx_product_category;
CREATE INDEX idx_product_created ON mercato_catalog.product (created_at DESC, product_id);
CREATE INDEX idx_product_category_created ON mercato_catalog.product (category_id, created_at DESC, product_id);

ALTER TABLE mercato_catalog.sku
    DROP CONSTRAINT fk_sku_product,
    ALTER COLUMN seller_id TYPE VARCHAR(64) COLLATE "C",
    DROP COLUMN spec_name,
    ADD COLUMN sku_code   VARCHAR(64) COLLATE "C" NOT NULL,
    ADD COLUMN attributes JSONB                   NOT NULL,
    ADD COLUMN spec_key   VARCHAR(64) COLLATE "C" NOT NULL,
    ADD COLUMN image_url  VARCHAR(2048),
    ADD CONSTRAINT fk_sku_product_seller
        FOREIGN KEY (product_id, seller_id) REFERENCES mercato_catalog.product (product_id, seller_id),
    ADD CONSTRAINT uq_sku_product_spec UNIQUE (product_id, spec_key),
    -- jsonb_array_length fails on anything but an array, and AND does not promise an order.
    ADD CONSTRAINT chk_sku_attributes CHECK (
        CASE WHEN jsonb_typeof(attributes) = 'array' THEN jsonb_array_length(attributes) <= 5 ELSE false END),
    ADD CONSTRAINT chk_sku_code CHECK (sku_code ~ '^[A-Za-z0-9._-]{1,64}$'),
    ADD CONSTRAINT chk_sku_spec_key CHECK (spec_key ~ '^[0-9a-f]{64}$'),
    -- SKUs are never deleted and positions only grow, so this also caps a product at 100 SKUs.
    ADD CONSTRAINT chk_sku_position CHECK (position BETWEEN 1 AND 100),
    ADD CONSTRAINT chk_sku_price_max CHECK (price_minor <= 10000000000);

CREATE UNIQUE INDEX uq_sku_seller_code ON mercato_catalog.sku (seller_id, lower(sku_code));

CREATE TABLE mercato_catalog.product_image (
    product_id VARCHAR(64) COLLATE "C" NOT NULL,
    position   INTEGER       NOT NULL,
    url        VARCHAR(2048) NOT NULL,
    is_primary BOOLEAN       NOT NULL,

    CONSTRAINT pk_product_image PRIMARY KEY (product_id, position),
    CONSTRAINT fk_product_image_product FOREIGN KEY (product_id) REFERENCES mercato_catalog.product (product_id),
    CONSTRAINT chk_product_image_position CHECK (position BETWEEN 1 AND 10)
);

CREATE UNIQUE INDEX uq_product_image_primary ON mercato_catalog.product_image (product_id) WHERE is_primary;
