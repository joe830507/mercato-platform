-- The read model is rebuilt from the catalog after this migration, so it is emptied instead of backfilled.
TRUNCATE mercato_search.product_index;

ALTER TABLE mercato_search.product_index
    ALTER COLUMN category_id TYPE VARCHAR(64) COLLATE "C",
    ADD COLUMN brand             VARCHAR(100),
    ADD COLUMN brand_key         TEXT,
    ADD COLUMN primary_image_url VARCHAR(2048),
    ADD COLUMN active_sku_ids    TEXT[] NOT NULL,
    ADD COLUMN base_text         TEXT   NOT NULL,
    ADD CONSTRAINT chk_product_index_version CHECK (version >= 1),
    ADD CONSTRAINT chk_product_index_brand CHECK ((brand IS NULL) = (brand_key IS NULL)),
    ADD CONSTRAINT chk_product_index_active_skus CHECK (visible = (cardinality(active_sku_ids) > 0));

CREATE INDEX idx_product_index_brand ON mercato_search.product_index (brand_key, listed_at DESC, product_id)
    WHERE visible;

-- Category names, so that a keyword can match them without renames touching any product. A deleted
-- category keeps its row as a tombstone: an older event arriving late cannot bring it back.
CREATE TABLE mercato_search.category_index (
    category_id VARCHAR(64) COLLATE "C" NOT NULL,
    version     BIGINT       NOT NULL,
    name        VARCHAR(100) NOT NULL,
    name_text   TEXT         NOT NULL,
    deleted     BOOLEAN      NOT NULL,

    CONSTRAINT pk_category_index PRIMARY KEY (category_id),
    CONSTRAINT chk_category_index_version CHECK (version >= 1)
);
