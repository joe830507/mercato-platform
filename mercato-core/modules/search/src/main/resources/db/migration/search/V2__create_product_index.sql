-- Read model built only from catalog events and the catalog module API; it can be dropped and
-- rebuilt at any time. One row per product, including products buyers may not see: their row keeps
-- the version, so an older event arriving late cannot bring a delisted product back.
-- Prices, tokens and search_text cover listed SKUs only.
CREATE TABLE mercato_search.product_index (
    product_id      VARCHAR(64) COLLATE "C" NOT NULL,
    version         BIGINT       NOT NULL,
    visible         BOOLEAN      NOT NULL,
    title           VARCHAR(200) NOT NULL,
    category_id     VARCHAR(64)  NOT NULL,
    category_path   TEXT[]       NOT NULL,
    currency        VARCHAR(3),
    min_price_minor BIGINT,
    max_price_minor BIGINT,
    sku_prices      BIGINT[]     NOT NULL,
    listed_at       TIMESTAMPTZ,
    title_text      TEXT         NOT NULL,
    search_text     TEXT         NOT NULL,
    tokens          TEXT[]       NOT NULL,

    CONSTRAINT pk_product_index PRIMARY KEY (product_id),
    CONSTRAINT chk_product_index_visible CHECK (
        NOT visible OR (currency IS NOT NULL AND min_price_minor IS NOT NULL
                        AND max_price_minor IS NOT NULL AND listed_at IS NOT NULL))
);

-- Keyword and category filters, alone or together. fastupdate is off so that new products never sit
-- in a pending list which every search has to scan.
CREATE INDEX idx_product_index_tokens_category ON mercato_search.product_index
    USING gin (tokens, category_path) WITH (fastupdate = off) WHERE visible;

-- One index per sort order; the unique product_id makes every order total.
CREATE INDEX idx_product_index_newest ON mercato_search.product_index (listed_at DESC, product_id) WHERE visible;
CREATE INDEX idx_product_index_price_asc ON mercato_search.product_index (min_price_minor, product_id) WHERE visible;
CREATE INDEX idx_product_index_price_desc ON mercato_search.product_index (min_price_minor DESC, product_id) WHERE visible;
