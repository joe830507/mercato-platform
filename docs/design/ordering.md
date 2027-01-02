# 結帳與訂單（Ordering）系統分析與設計

> **依據**：[訂單 PRD & SRS](../ordering/prd-srs.md)（以下簡稱 PRD）、[付款 PRD & SRS](../payment/prd-srs.md)、[`mercato.md`](../mercato.md) 第六至十一節、[測試計畫](../p0a-test-plan.md)。庫存與購物車的介面以[庫存設計](inventory.md)、[購物車設計](cart.md)定案的內容為準。需求內容不在此重抄，只寫怎麼做。
> **架構取捨**：[ADR-0016](../adr/ADR-0016-checkout-lease-and-single-payment-decision.md)（結帳租約、付款單向依賴、每筆付款只裁決一次）、[ADR-0005](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md)（競態仲裁）、[ADR-0004](../adr/ADR-0004-transactional-outbox-and-event-publisher-abstraction.md)、[ADR-0008](../adr/ADR-0008-identity-and-authorization-boundary.md)、[ADR-0012](../adr/ADR-0012-jooq-data-access.md)。
> **標示**：〔已實作〕是 main（`ea37ae3`）上已有的行為，其餘都是本次設計、尚未寫程式。「實測」指 2027-01-02 在拋棄式 PostgreSQL 18.7 容器執行 SQL，不代表 Java 已完成。

## 一、範圍與元件

### 1.1 範圍

PRD 的 P0：冪等結帳、訂單狀態機、付款裁決、逾時、取消、後台履約、自動完成、查詢與個資保護。不含 OpenAPI（後端下一步產出）、畫面，以及金流呼叫、退款執行與對帳（模組六）。

### 1.2 元件與相依

```mermaid
flowchart LR
    BUYER["買家"]
    STAFF["後台員工"]
    subgraph CORE["mercato-core"]
        subgraph ORD["ordering"]
            WEB["買家與後台 API"]
            CHK["結帳服務<br/>冪等、租約、補償"]
            FSM["訂單狀態機<br/>唯一能改訂單狀態"]
            PAYC["付款事件消費者<br/>裁決"]
            JOB["逾時掃描、自動完成"]
            LOOK["CheckoutOrderLookup 實作"]
        end
        PAY["payment"]
        CAT["catalog"]
        INV["inventory"]
        IAM["iam"]
        CART["cart"]
        OB["outbox-core"]
    end
    DB[("mercato_ordering")]
    REDIS[("Redis<br/>結帳限流")]
    BUYER --> WEB
    STAFF --> WEB
    WEB --> CHK
    WEB --> FSM
    WEB -- "iam.api：身分、權限、審計" --> IAM
    CHK -- "catalog.api：價格與狀態" --> CAT
    CHK -- "inventory.api：預留、釋放" --> INV
    CHK --> REDIS
    PAYC --> FSM
    PAYC -- "inventory.api：重新保留" --> INV
    JOB --> FSM
    LOOK -- "實作 inventory.api 的介面" --> INV
    CHK --> DB
    FSM --> DB
    FSM -- "同交易寫事件與指令" --> OB
    PAY -- "ordering.api：唯讀查詢" --> ORD
    OB -. "order.created" .-> CART
    OB -. "request_refund" .-> PAY
    OB -. "付款成功、退款完成" .-> PAYC
    OB -. "庫存指令" .-> INV
```

實線是編譯期相依的方向（使用者、資料庫與 Redis 除外），虛線是事件投遞。

| 模組 | 依賴 | 不依賴 |
| ----- | ----- | ----- |
| `ordering` | `catalog.api`、`inventory.api`、`iam.api`、`outbox-core`、`event-envelope` | `payment`、`cart` |
| `payment` | `ordering.api`（唯讀）、`iam.api` | – |
| `inventory` | `catalog.api`、`iam.api` | `ordering`（反查介面定義在自己的 `api`） |
| `cart` | `catalog.api`、`inventory.api`、`iam.api` | `ordering` |

**沒有循環**：`payment → ordering → inventory → catalog` 是單一方向，`iam` 不依賴其他領域模組。`arch-tests` 的 `noCyclesBetweenDomainModules` 會持續把關。`ordering` 與 `payment`、`cart` 之間只共用事件契約，各自定義所需欄位的 record。

### 1.3 必守規則

1. **有訂單就一定有庫存。** 任何中斷、重試、接手之後都成立，證明見 [4.3](#43-每個中斷點的結果)。
2. **訂單狀態只有一個入口。** 付款、逾時、取消、履約都走同一個狀態機服務，其他程式不可更新 `orders.status`。
3. **每筆付款只裁決一次。** 裁決後不因重送、補貨或換個事件編號而改變。
4. **失去租約的人什麼都不能做**，包括釋放庫存。
5. **收件資訊只存在 `order_recipients`。** 事件、日誌、審計、裁決與固定結果都不含收件資訊。

## 二、資料模型

### 2.1 ER 圖

```mermaid
erDiagram
    checkout_requests ||--o{ checkout_sessions : "依序產生"
    checkout_sessions ||--o{ orders : "P0 最多一張"
    orders ||--|{ order_items : "明細快照"
    orders ||--|| order_recipients : "收件快照"
    orders ||--|{ order_status_history : "狀態歷程"
    orders ||--o{ order_transition_rejections : "被拒的轉換"
    checkout_sessions ||--o{ payment_decisions : "每筆付款一列"
    checkout_requests {
        varchar request_id PK
        varchar buyer_id UK "與鍵合起來唯一"
        varchar idempotency_key UK
        varchar content_hash "SHA-256"
        varchar status "PROCESSING、COMPLETED"
        uuid lease_token "每次接手都換新"
        timestamptz lease_until
        varchar checkout_id "目前的工作階段"
        smallint result_status "固定結果"
        varchar result_code
        jsonb result_body
    }
    checkout_sessions {
        varchar checkout_id PK
        varchar request_id FK
        varchar status "OPEN、ORDERED、VOIDED"
        jsonb items "檢查通過時的品項快照"
        bigint total_amount_minor
        timestamptz payment_deadline_at
        varchar settled_payment_id "唯一有效付款"
        timestamptz created_at "付款期限的起點"
    }
    orders {
        varchar order_id PK
        varchar order_no UK
        varchar checkout_id FK
        varchar buyer_id "Token 的 sub"
        varchar seller_id
        varchar status
        bigint version
        bigint total_amount_minor
        timestamptz payment_deadline_at
        varchar carrier
        varchar tracking_number
    }
    order_items {
        varchar order_id PK, FK
        varchar sku_id PK
        varchar product_title
        varchar spec_name
        bigint unit_price_minor
        integer quantity
    }
    order_recipients {
        varchar order_id PK, FK
        varchar recipient_name
        varchar phone
        varchar address
    }
    order_status_history {
        varchar order_id PK, FK
        bigint order_version PK
        varchar from_status
        varchar to_status
        varchar trigger_code
        varchar actor_type
        varchar reason
    }
    order_transition_rejections {
        bigint rejection_id PK
        varchar order_id FK
        varchar current_status
        varchar trigger_code
    }
    payment_decisions {
        varchar payment_id PK
        varchar checkout_id FK
        varchar order_id FK
        varchar decision "SETTLED、REFUND"
        varchar refund_reason
        timestamptz first_confirmed_at
    }
```

圖中省略部分金額與時間欄位，完整內容見 [2.3](#23-v2-migration-草案)。沒有跨 schema 的外鍵。

### 2.2 欄位、約束與索引

**為什麼是兩張表**：建單失敗並釋放庫存後，`inventory` 會永遠關閉那個 `checkout_id`，同一把鍵重試必須換新的。一把鍵因此可能先後有多個工作階段。

| 項目 | 規則 |
| ----- | ----- |
| 內部編號 | 沿用現有慣例：前綴加上去掉連字號的 UUIDv7。請求 `crq_`、結帳 `chk_`、訂單 `ord_` |
| `uq_checkout_requests_key` | `(buyer_id, idempotency_key)` 唯一，併發的第一次請求在此排隊 |
| `chk_checkout_requests_result` | 固定結果只能是 201，或三種業務 `409`；完成後不可再有租約 |
| `uq_checkout_sessions_live` | 一把鍵最多一個 `OPEN` 或 `ORDERED` 的工作階段。即使程式有錯，資料庫也不允許一把鍵產生兩張訂單 |
| `checkout_sessions.items` | JSONB 陣列，只在建單時整份讀出，不用來查詢。每筆含 `skuId`、`sellerId`、`productId`、`productTitle`、`specName`、`attributes`、`unitPriceMinor`、`quantity` |
| `chk_checkout_sessions_settled` | 沒有建單的工作階段不可能有有效付款 |
| `uq_orders_checkout_seller` | 一次結帳、每個賣家最多一張訂單。P0 只有一個賣家，P2 拆單時不必改約束 |
| `chk_orders_*` | 金額平衡、台幣是 100 的倍數；付款、出貨、送達、完成時間與狀態一致 |
| `order_status_history` 主鍵 | `(order_id, order_version)`。建單是第 1 版，每次轉換加一，所以歷程不會缺漏或重複 |
| `uq_payment_decisions_settled` | 一次結帳最多一筆 `SETTLED`，是「只有一筆有效付款」的最後防線 |
| 不可修改的表 | `order_items`、`order_status_history`、`payment_decisions` 以 trigger 擋下 `UPDATE`、`DELETE`、`TRUNCATE`，做法同 `audit_logs` |
| `order_recipients` | 應用程式沒有更新它的方法，但不加 trigger：日後依法刪除個資時必須能清除 |

* **物流資料放在 `orders`**，不另建 `shipments`：P0 一張訂單只出貨一次，放在同一列才能用 CHECK 保證「已出貨就有單號」。P2 分批出貨時再拆表。
* 時間欄位都沒有預設值，一律由應用層的 `Clock` 傳入。

| 索引 | 用途 |
| ----- | ----- |
| `idx_orders_buyer` | 買家清單，由新到舊 |
| `idx_orders_created`、`idx_orders_status_created` | 後台清單，不篩選或依狀態篩選 |
| `idx_orders_payment_due`（部分索引） | 逾時掃描，只含待付款 |
| `idx_orders_auto_complete`（部分索引） | 自動完成，只含已送達 |

### 2.3 V2 migration 草案

檔名 `V2__create_checkout_and_order_tables.sql`。`V1` 只建立了 schema，不修改。目前沒有任何資料，不需回填，也不需停機。

```sql
-- Timestamps have no DEFAULT on purpose: the application always supplies them from its Clock.
-- Recipient data lives only in order_recipients.

-- One row per (buyer, Idempotency-Key). Decides who may work on the checkout and keeps the final answer.
CREATE TABLE mercato_ordering.checkout_requests (
    request_id      VARCHAR(64)  NOT NULL,
    buyer_id        VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(64)  NOT NULL,
    content_hash    VARCHAR(64)  NOT NULL,
    status          VARCHAR(16)  NOT NULL,
    lease_token     UUID,
    lease_until     TIMESTAMPTZ,
    checkout_id     VARCHAR(64),
    result_status   SMALLINT,
    result_code     VARCHAR(64),
    result_body     JSONB,
    created_at      TIMESTAMPTZ  NOT NULL,
    updated_at      TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_checkout_requests PRIMARY KEY (request_id),
    CONSTRAINT uq_checkout_requests_key UNIQUE (buyer_id, idempotency_key),
    CONSTRAINT chk_checkout_requests_hash CHECK (content_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_checkout_requests_lease CHECK ((lease_token IS NULL) = (lease_until IS NULL)),
    CONSTRAINT chk_checkout_requests_result CHECK (
        (status = 'PROCESSING' AND result_status IS NULL AND result_code IS NULL AND result_body IS NULL)
        OR (status = 'COMPLETED' AND lease_token IS NULL
            AND result_status IS NOT NULL AND result_body IS NOT NULL
            AND ((result_status = 201 AND result_code IS NULL AND checkout_id IS NOT NULL)
                OR (result_status = 409 AND result_code IS NOT NULL
                    AND result_code IN ('ITEM_UNAVAILABLE', 'PRICE_CHANGED', 'OUT_OF_STOCK'))))
    )
);

-- One row per checkout_id. A request gets a new session after its previous one was voided.
CREATE TABLE mercato_ordering.checkout_sessions (
    checkout_id           VARCHAR(64) NOT NULL,
    request_id            VARCHAR(64) NOT NULL,
    status                VARCHAR(16) NOT NULL,
    items                 JSONB       NOT NULL,
    currency              VARCHAR(3)  NOT NULL,
    subtotal_minor        BIGINT      NOT NULL,
    shipping_fee_minor    BIGINT      NOT NULL,
    discount_amount_minor BIGINT      NOT NULL,
    total_amount_minor    BIGINT      NOT NULL,
    payment_deadline_at   TIMESTAMPTZ NOT NULL,
    settled_payment_id    VARCHAR(64),
    created_at            TIMESTAMPTZ NOT NULL,
    updated_at            TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_checkout_sessions PRIMARY KEY (checkout_id),
    CONSTRAINT fk_checkout_sessions_request
        FOREIGN KEY (request_id) REFERENCES mercato_ordering.checkout_requests (request_id),
    CONSTRAINT chk_checkout_sessions_status CHECK (status IN ('OPEN', 'ORDERED', 'VOIDED')),
    CONSTRAINT chk_checkout_sessions_items
        CHECK (jsonb_typeof(items) = 'array' AND jsonb_array_length(items) > 0),
    CONSTRAINT chk_checkout_sessions_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_checkout_sessions_amounts CHECK (
        subtotal_minor > 0 AND shipping_fee_minor >= 0 AND discount_amount_minor >= 0
        AND total_amount_minor > 0
        AND total_amount_minor = subtotal_minor + shipping_fee_minor - discount_amount_minor),
    CONSTRAINT chk_checkout_sessions_deadline CHECK (payment_deadline_at > created_at),
    CONSTRAINT chk_checkout_sessions_settled CHECK (settled_payment_id IS NULL OR status = 'ORDERED')
);

-- A request never has two live sessions, so one key can never produce two orders.
CREATE UNIQUE INDEX uq_checkout_sessions_live
    ON mercato_ordering.checkout_sessions (request_id)
    WHERE status IN ('OPEN', 'ORDERED');

CREATE TABLE mercato_ordering.orders (
    order_id              VARCHAR(64)  NOT NULL,
    order_no              VARCHAR(19)  NOT NULL,
    checkout_id           VARCHAR(64)  NOT NULL,
    buyer_id              VARCHAR(128) NOT NULL,
    seller_id             VARCHAR(64)  NOT NULL,
    status                VARCHAR(24)  NOT NULL,
    version               BIGINT       NOT NULL,
    currency              VARCHAR(3)   NOT NULL,
    subtotal_minor        BIGINT       NOT NULL,
    shipping_fee_minor    BIGINT       NOT NULL,
    discount_amount_minor BIGINT       NOT NULL,
    total_amount_minor    BIGINT       NOT NULL,
    payment_deadline_at   TIMESTAMPTZ  NOT NULL,
    carrier               VARCHAR(50),
    tracking_number       VARCHAR(50),
    paid_at               TIMESTAMPTZ,
    shipped_at            TIMESTAMPTZ,
    delivered_at          TIMESTAMPTZ,
    completed_at          TIMESTAMPTZ,
    created_at            TIMESTAMPTZ  NOT NULL,
    updated_at            TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_orders PRIMARY KEY (order_id),
    CONSTRAINT uq_orders_order_no UNIQUE (order_no),
    -- One order per seller in a checkout; P0 has a single seller.
    CONSTRAINT uq_orders_checkout_seller UNIQUE (checkout_id, seller_id),
    CONSTRAINT fk_orders_checkout
        FOREIGN KEY (checkout_id) REFERENCES mercato_ordering.checkout_sessions (checkout_id),
    CONSTRAINT chk_orders_order_no CHECK (order_no ~ '^ORD-[0-9]{8}-[2-9A-HJKMNP-TV-Z]{6}$'),
    CONSTRAINT chk_orders_status CHECK (status IN (
        'PENDING_PAYMENT', 'PAID', 'PREPARING', 'SHIPPED', 'DELIVERED', 'COMPLETED',
        'CANCELLING', 'CANCELLED', 'EXPIRED')),
    CONSTRAINT chk_orders_version CHECK (version >= 1),
    CONSTRAINT chk_orders_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_orders_amounts CHECK (
        subtotal_minor > 0 AND shipping_fee_minor >= 0 AND discount_amount_minor >= 0
        AND total_amount_minor > 0
        AND total_amount_minor = subtotal_minor + shipping_fee_minor - discount_amount_minor),
    CONSTRAINT chk_orders_twd_whole_dollar CHECK (currency <> 'TWD' OR total_amount_minor % 100 = 0),
    CONSTRAINT chk_orders_paid CHECK (
        (status NOT IN ('PENDING_PAYMENT', 'EXPIRED') OR paid_at IS NULL)
        AND (status NOT IN ('PAID', 'PREPARING', 'SHIPPED', 'DELIVERED', 'COMPLETED', 'CANCELLING')
            OR paid_at IS NOT NULL)),
    CONSTRAINT chk_orders_shipped CHECK (
        (status IN ('SHIPPED', 'DELIVERED', 'COMPLETED')) = (shipped_at IS NOT NULL)
        AND (shipped_at IS NULL) = (carrier IS NULL)
        AND (shipped_at IS NULL) = (tracking_number IS NULL)),
    CONSTRAINT chk_orders_delivered CHECK ((status IN ('DELIVERED', 'COMPLETED')) = (delivered_at IS NOT NULL)),
    CONSTRAINT chk_orders_completed CHECK ((status = 'COMPLETED') = (completed_at IS NOT NULL))
);

CREATE INDEX idx_orders_buyer ON mercato_ordering.orders (buyer_id, created_at DESC, order_id DESC);
CREATE INDEX idx_orders_created ON mercato_ordering.orders (created_at DESC, order_id DESC);
CREATE INDEX idx_orders_status_created
    ON mercato_ordering.orders (status, created_at DESC, order_id DESC);
CREATE INDEX idx_orders_payment_due
    ON mercato_ordering.orders (payment_deadline_at, order_id) WHERE status = 'PENDING_PAYMENT';
CREATE INDEX idx_orders_auto_complete
    ON mercato_ordering.orders (delivered_at, order_id) WHERE status = 'DELIVERED';

CREATE TABLE mercato_ordering.order_items (
    order_id         VARCHAR(64)  NOT NULL,
    sku_id           VARCHAR(64)  NOT NULL,
    line_no          SMALLINT     NOT NULL,
    product_id       VARCHAR(64)  NOT NULL,
    product_title    VARCHAR(200) NOT NULL,
    spec_name        VARCHAR(512) NOT NULL,
    attributes       JSONB        NOT NULL,
    unit_price_minor BIGINT       NOT NULL,
    quantity         INTEGER      NOT NULL,
    subtotal_minor   BIGINT       NOT NULL,

    CONSTRAINT pk_order_items PRIMARY KEY (order_id, sku_id),
    CONSTRAINT uq_order_items_line UNIQUE (order_id, line_no),
    CONSTRAINT fk_order_items_order
        FOREIGN KEY (order_id) REFERENCES mercato_ordering.orders (order_id),
    CONSTRAINT chk_order_items_amounts CHECK (
        line_no >= 1 AND unit_price_minor > 0 AND quantity > 0
        AND subtotal_minor = unit_price_minor * quantity)
);

CREATE TABLE mercato_ordering.order_recipients (
    order_id       VARCHAR(64)  NOT NULL,
    recipient_name VARCHAR(50)  NOT NULL,
    phone          VARCHAR(10)  NOT NULL,
    address        VARCHAR(200) NOT NULL,
    created_at     TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_order_recipients PRIMARY KEY (order_id),
    CONSTRAINT fk_order_recipients_order
        FOREIGN KEY (order_id) REFERENCES mercato_ordering.orders (order_id),
    CONSTRAINT chk_order_recipients_phone CHECK (phone ~ '^09[0-9]{8}$')
);

-- order_version makes the history gapless: version 1 is the creation, every transition adds one.
CREATE TABLE mercato_ordering.order_status_history (
    order_id       VARCHAR(64)  NOT NULL,
    order_version  BIGINT       NOT NULL,
    from_status    VARCHAR(24),
    to_status      VARCHAR(24)  NOT NULL,
    trigger_code   VARCHAR(32)  NOT NULL,
    actor_type     VARCHAR(16)  NOT NULL,
    actor_id       VARCHAR(128),
    reason         VARCHAR(500),
    correlation_id VARCHAR(128) NOT NULL,
    occurred_at    TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_order_status_history PRIMARY KEY (order_id, order_version),
    CONSTRAINT fk_order_status_history_order
        FOREIGN KEY (order_id) REFERENCES mercato_ordering.orders (order_id),
    CONSTRAINT chk_order_status_history_first CHECK ((order_version = 1) = (from_status IS NULL)),
    CONSTRAINT chk_order_status_history_actor CHECK (
        (actor_type IN ('BUYER', 'STAFF') AND actor_id IS NOT NULL)
        OR (actor_type IN ('SYSTEM', 'PAYMENT') AND actor_id IS NULL))
);

CREATE TABLE mercato_ordering.order_transition_rejections (
    rejection_id   BIGINT GENERATED ALWAYS AS IDENTITY,
    order_id       VARCHAR(64)  NOT NULL,
    current_status VARCHAR(24)  NOT NULL,
    trigger_code   VARCHAR(32)  NOT NULL,
    actor_type     VARCHAR(16)  NOT NULL,
    actor_id       VARCHAR(128) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    occurred_at    TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_order_transition_rejections PRIMARY KEY (rejection_id),
    CONSTRAINT fk_order_transition_rejections_order
        FOREIGN KEY (order_id) REFERENCES mercato_ordering.orders (order_id),
    CONSTRAINT chk_order_transition_rejections_actor CHECK (actor_type IN ('BUYER', 'STAFF'))
);

CREATE INDEX idx_order_transition_rejections_order
    ON mercato_ordering.order_transition_rejections (order_id, rejection_id);

-- Each payment is decided exactly once, whatever number of events report it.
CREATE TABLE mercato_ordering.payment_decisions (
    payment_id         VARCHAR(64) NOT NULL,
    checkout_id        VARCHAR(64) NOT NULL,
    order_id           VARCHAR(64) NOT NULL,
    decision           VARCHAR(16) NOT NULL,
    refund_reason      VARCHAR(32),
    amount_minor       BIGINT      NOT NULL,
    currency           VARCHAR(3)  NOT NULL,
    first_confirmed_at TIMESTAMPTZ NOT NULL,
    event_id           UUID        NOT NULL,
    decided_at         TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_payment_decisions PRIMARY KEY (payment_id),
    CONSTRAINT fk_payment_decisions_checkout
        FOREIGN KEY (checkout_id) REFERENCES mercato_ordering.checkout_sessions (checkout_id),
    CONSTRAINT fk_payment_decisions_order
        FOREIGN KEY (order_id) REFERENCES mercato_ordering.orders (order_id),
    CONSTRAINT chk_payment_decisions_outcome CHECK (
        (decision = 'SETTLED' AND refund_reason IS NULL)
        OR (decision = 'REFUND' AND refund_reason IS NOT NULL AND refund_reason IN (
            'DUPLICATE_PAYMENT', 'ORDER_CANCELLED', 'LATE_PAYMENT',
            'OUT_OF_STOCK', 'STOCK_NOT_RECOVERABLE'))),
    CONSTRAINT chk_payment_decisions_amount CHECK (amount_minor > 0)
);

-- Backstop for "at most one effective payment per checkout".
CREATE UNIQUE INDEX uq_payment_decisions_settled
    ON mercato_ordering.payment_decisions (checkout_id) WHERE decision = 'SETTLED';

-- Facts that must never change once written. order_recipients is left out: erasing personal data must stay possible.
CREATE FUNCTION mercato_ordering.prevent_mutation()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION '%.% is append-only; % is not permitted', TG_TABLE_SCHEMA, TG_TABLE_NAME, TG_OP;
END;
$$;

CREATE TRIGGER trg_order_items_prevent_mutation
    BEFORE UPDATE OR DELETE ON mercato_ordering.order_items
    FOR EACH ROW EXECUTE FUNCTION mercato_ordering.prevent_mutation();
CREATE TRIGGER trg_order_items_prevent_truncate
    BEFORE TRUNCATE ON mercato_ordering.order_items
    FOR EACH STATEMENT EXECUTE FUNCTION mercato_ordering.prevent_mutation();

CREATE TRIGGER trg_order_status_history_prevent_mutation
    BEFORE UPDATE OR DELETE ON mercato_ordering.order_status_history
    FOR EACH ROW EXECUTE FUNCTION mercato_ordering.prevent_mutation();
CREATE TRIGGER trg_order_status_history_prevent_truncate
    BEFORE TRUNCATE ON mercato_ordering.order_status_history
    FOR EACH STATEMENT EXECUTE FUNCTION mercato_ordering.prevent_mutation();

CREATE TRIGGER trg_payment_decisions_prevent_mutation
    BEFORE UPDATE OR DELETE ON mercato_ordering.payment_decisions
    FOR EACH ROW EXECUTE FUNCTION mercato_ordering.prevent_mutation();
CREATE TRIGGER trg_payment_decisions_prevent_truncate
    BEFORE TRUNCATE ON mercato_ordering.payment_decisions
    FOR EACH STATEMENT EXECUTE FUNCTION mercato_ordering.prevent_mutation();
```

### 2.4 實測結果

2027-01-02，`postgres:18.7-alpine` 拋棄式容器，依序執行 Outbox V1 與 V2、庫存 V1 與 V2、本模組 V1 與 V2。庫存操作照 `InventoryService` 的 SQL 與鎖順序重寫，逾時設定同[第九節](#九交易鎖與逾時)。每個請求用獨立連線，結束後已清除容器。

**結帳**

| 項目 | 結果 |
| ----- | ----- |
| 20 個連線同鍵同時結帳，共 20 輪 | 每輪 20 個回應完全相同（201），都只有 1 筆請求、1 張訂單、1 次預留 |
| 第一個請求當機，租約到期後 20 個連線同時重送 | 只有一個接手，20 個回應相同，1 張訂單 |
| 同鍵不同內容；另一位買家用相同的鍵 | `IDEMPOTENCY_KEY_CONFLICT`；互不影響 |
| 40 位買家搶最後 1 件 | 1 筆成功、39 筆缺貨 |
| **舊執行者失去租約後建單** | 接手者建單前與建單後各試一次，都被 `lease_token` 擋下 |
| **舊執行者失去租約後補償** | 同樣兩次都被擋下，接手者的預留維持 `HELD` |
| 滿 2 分鐘後接手 | 舊工作階段作廢並釋放；舊執行者再預留得到 `CHECKOUT_CLOSED`；新的 `checkout_id` 建單成功 |
| 缺貨定案後補貨，舊執行者再預留 | `CHECKOUT_CLOSED`，不會占住庫存 |
| 舊執行者正在建單時有人接手 | 接手者等請求列的鎖，之後直接取得已完成的結果 |
| 提交當下中斷連線 | 沒有提交：補償成功釋放。已提交但沒收到回應：補償被擋下，讀到已保存的 201 |
| 到達付款期限才建單 | 被擋下，沒有訂單 |
| 單號撞號 | 連撞兩次後第三次成功；連撞五次放棄，交易回滾後可正常補償；兩個連線同時用同一個單號，後到的自動改用下一個 |

**狀態與付款**

| 項目 | 結果 |
| ----- | ----- |
| 取消撞出貨，100 輪 | 每輪一方成功、一方 409。出貨勝 64 次，沒有回補或退款；取消勝 36 次，各有一筆回補與退款指令 |
| 付款撞逾時，200 輪 | 100 輪逾時先完成，重新保留後轉已付款；100 輪付款先完成。結果都是已付款，預留都是 `COMMITTED` |
| 同一 `paymentId` 的兩個不同事件同時到達，50 輪 | 每輪恰好一次裁決，另一次略過 |
| 缺貨要求退款後補貨，同一 `paymentId` 再來一個事件 | 略過，不會又轉已付款；寬限期內的另一筆付款仍可成立，退款指令只有一筆 |
| 兩筆不同付款同時到達，50 輪 | 一筆有效，另一筆以重複付款退款 |
| 恢復途中中斷，兩小時後重送同一事件 | 中斷後訂單 `EXPIRED`、預留 `RELEASED`、沒有 Inbox 紀錄；重送後 `PAID`、`COMMITTED` |
| 寬限期邊界（逾時已處理） | 剛好期限、加 30 分：已付款。加 30 分 1 毫秒：退款 |
| 金額不符 | 整筆回滾，訂單不變，沒有裁決 |
| 20 個連線各隨機執行 60 次付款、逾時、取消、接單、出貨、投遞 | 1,200 次操作，沒有死鎖，沒有等鎖逾時 |
| 全部結束後檢查 | I2、I4、I8、I10 與「有訂單就有庫存」都成立；沒有無主的 `HELD`；資料庫死鎖計數 0 |

**約束與查詢**

| 項目 | 結果 |
| ----- | ----- |
| 約束 | 第二個有效工作階段、同一結帳第二張訂單、第二筆有效付款：`23505`。手機格式、單號含 `O`、金額不平衡：`23514`。修改歷程、刪除明細、清空裁決：被 trigger 拒絕 |
| 請求結果的 NULL 漏洞 | CHECK 算出 NULL 時 PostgreSQL 會放行，所以 `chk_checkout_requests_result` 明寫 `IS NOT NULL`。`COMPLETED` 但沒有 `result_status`、`409` 但沒有 `result_code`：都是 `23514`；處理中、`201` 與三種 `409` 仍可寫入。V2 其他 25 個 CHECK 以各欄位的代表值（可為空的欄位含 NULL）組合計算，都不會得到 NULL |
| 等鎖逾時 | 3 秒後 `55P03`，沒有變更。逾時掃描遇到鎖住的訂單直接略過 |
| 查詢計畫（50 萬張訂單） | 買家清單 0.6 毫秒，後台清單與兩種掃描都在 0.1 毫秒以內，一次反查 100 個 `checkout_id` 0.8 毫秒，都使用上表的索引 |

## 三、狀態機

### 3.1 狀態圖

```mermaid
stateDiagram-v2
    [*] --> PENDING_PAYMENT : 結帳建單
    PENDING_PAYMENT --> PAID : 付款裁決成立
    PENDING_PAYMENT --> EXPIRED : 逾時掃描或過晚付款
    PENDING_PAYMENT --> CANCELLED : 買家取消
    EXPIRED --> PAID : 寬限期內且重新保留成功
    PAID --> PREPARING : 接單
    PAID --> CANCELLING : 買家或後台取消
    PREPARING --> SHIPPED : 出貨
    PREPARING --> CANCELLING : 買家或後台取消
    CANCELLING --> CANCELLED : 有效付款退款完成
    SHIPPED --> DELIVERED : 標記送達
    DELIVERED --> COMPLETED : 買家確認或滿 7 天
    CANCELLED --> [*]
    COMPLETED --> [*]
```

`EXPIRED` 在寬限期內還能恢復，所以不是真正的終點。付款失敗不改變訂單狀態。

### 3.2 轉換表

建單寫入第一筆狀態歷程，`trigger_code` 是 `CHECKOUT`、操作者是 `BUYER`；建單不算轉換。只有以下 11 種轉換，其他組合一律拒絕。庫存指令走 `mercato.inventory.commands.v1`，退款指令走 `mercato.payment.commands.v1`。

| 從 | 到 | 誰可以觸發 | `trigger_code` | 條件 | 同交易寫出 |
| ----- | ----- | ----- | ----- | ----- | ----- |
| `PENDING_PAYMENT` | `PAID` | 付款事件 | `PAYMENT_CONFIRMED` | 裁決成立 | `commit_reservation` |
| `PENDING_PAYMENT` | `EXPIRED` | 系統排程 | `PAYMENT_TIMEOUT` | `payment_deadline_at <= now` | `release_reservation` |
| `PENDING_PAYMENT` | `EXPIRED` | 付款事件 | `LATE_PAYMENT` | 首次確認超過期限 30 分鐘 | `release_reservation`、`request_refund` |
| `PENDING_PAYMENT` | `CANCELLED` | 買家 | `BUYER_CANCEL` | 本人、有原因 | `release_reservation` |
| `EXPIRED` | `PAID` | 付款事件 | `PAYMENT_RECOVERED` | 寬限期內，`reacquire` 成功 | 無，`reacquire` 已直接確認售出 |
| `PAID` | `PREPARING` | 後台 | `ACCEPT` | `order:ship` | 無 |
| `PAID`、`PREPARING` | `CANCELLING` | 買家、後台 | `BUYER_CANCEL`、`STAFF_CANCEL` | 有原因 | `cancel_restock`、`request_refund` |
| `PREPARING` | `SHIPPED` | 後台 | `SHIP` | 物流商與單號 | 無 |
| `SHIPPED` | `DELIVERED` | 後台 | `DELIVER` | – | 無 |
| `DELIVERED` | `COMPLETED` | 買家、系統排程 | `CONFIRM_RECEIPT`、`AUTO_COMPLETE` | 排程：`delivered_at <= now - 7 天` | 無 |
| `CANCELLING` | `CANCELLED` | 付款事件 | `REFUND_COMPLETED` | 退款的是有效付款 | 無 |

**API 操作遇到各狀態的結果**（200 代表重複，不寫歷程；409 是 `INVALID_STATUS_TRANSITION`）：

| 目前狀態 | 買家取消 | 後台取消 | 接單 | 出貨 | 標記送達 | 確認收貨 |
| ----- | :-----: | :-----: | :-----: | :-----: | :-----: | :-----: |
| `PENDING_PAYMENT` | ✓ | 409 | 409 | 409 | 409 | 409 |
| `PAID` | ✓ | ✓ | ✓ | 409 | 409 | 409 |
| `PREPARING` | ✓ | ✓ | 200 | ✓ | 409 | 409 |
| `SHIPPED` | 409 | 409 | 409 | 單號相同 200，否則 409 | ✓ | 409 |
| `DELIVERED` | 409 | 409 | 409 | 409 | 200 | ✓ |
| `COMPLETED` | 409 | 409 | 409 | 409 | 409 | 200 |
| `CANCELLING`、`CANCELLED` | 200 | 200 | 409 | 409 | 409 | 409 |
| `EXPIRED` | 409 | 409 | 409 | 409 | 409 | 409 |

* **後台不能取消待付款的訂單**：PRD 只開放買家，且 15 分鐘後會自動釋放。P0 維持不開放，見 [17.3](#173-已定事項)。
* **重複取消不更換原因**，保留第一次的原因。
* **出貨重送**只有物流商與單號都相同才算重複。填錯單號後不能改，是 P0 的已知限制；P1 新增更正功能並寫審計。

### 3.3 轉換的寫法

1. `SELECT ... FOR UPDATE` 鎖住訂單列，讀出狀態與判斷所需的欄位。
2. 依轉換表判斷：可轉換、重複，或拒絕。
3. `UPDATE orders SET status = :target, version = version + 1, ... WHERE order_id = :id AND status = :expected`。影響列數不是 1 就丟例外並回滾。
4. 同一交易寫入狀態歷程與 Outbox 指令。

第 1 步讓同時到達的請求排隊，後到的會看到最新狀態再判斷，所以「搶輸後重讀再依表判斷」不需要另外的重試。第 3 步的條件是最後防線，防止將來有人漏了加鎖。

**被拒絕的轉換**：先結束並回滾主交易，再用獨立交易寫入 `order_transition_rejections`；後台操作再寫一筆 `DENIED` 審計。順序不可顛倒：主交易還鎖著訂單列時，獨立交易會因外鍵檢查而等它，等到逾時。排程與付款事件不寫拒絕紀錄，它們遇到狀態已變是正常結果。

`checkout_sessions.settled_payment_id` 與轉已付款在同一交易寫入，所以取消時鎖住訂單後，直接讀這個欄位就是正確的付款編號，不必鎖工作階段。已付款的訂單讀不到它代表資料錯誤，回 `500` 並寫 `ERROR`。

## 四、結帳

### 4.1 冪等鍵與租約

`checkout_requests` 決定誰可以處理這把鍵，並保存最後結果。

* **鍵的格式**：`[A-Za-z0-9_-]{1,64}`，與庫存調帳相同。以買家為範圍，P0 不刪除。
* **內容雜湊**：SHA-256，內容依序為版本、依 `skuId` 排序的品項（`skuId`、數量、`expectedPriceMinor`）、正規化後的姓名、手機、地址，每個欄位前加長度以避免拼接混淆。品項順序、JSON 空白與手機寫法不同，都視為相同內容。
* **租約**：30 秒（可設定），以注入的 `Clock` 計算。每次接手換新的 `lease_token`，它是這次執行的憑證，之後每個寫入都要核對。
* **查鍵在限流之前**，所以已存在的鍵不受限流影響。

| 鍵的狀態 | 結果 |
| ----- | ----- |
| 不存在 | 通過限流後新增並取得租約 |
| 內容不同（不論狀態） | `409 IDEMPOTENCY_KEY_CONFLICT` |
| 已完成 | 回保存的狀態碼與內容 |
| 處理中，租約有效 | 等待，最多 5 秒；仍未完成回 `409 CHECKOUT_IN_PROGRESS` |
| 處理中，租約到期或已放掉 | 換新 `lease_token` 後接手 |

**固定結果**只有 201、`ITEM_UNAVAILABLE`、`PRICE_CHANGED`、`OUT_OF_STOCK`。保存的是狀態碼、`code` 與回應資料，重送時重新組成回應，只有 `correlationId` 不同。成功回應不含訂單狀態與收件資訊，避免重送時顯示過期的狀態或多存一份個資。

**其他錯誤立刻放掉租約**（清空 `lease_token`、`lease_until`），買家可以馬上用同一把鍵重試。已經有工作階段時，依 [4.4](#44-接手與補償) 先作廢。

**等待不可占用資料庫連線**：每 200 毫秒以一個短查詢看一次狀態，查完立刻歸還連線，不加鎖。等待的執行緒仍會占用 Web 執行緒，因此每個實例最多 50 個等待者（可設定），超過就直接回 `409 CHECKOUT_IN_PROGRESS`。等待使用真實時間，不受測試用的 `Clock` 影響。

### 4.2 流程

```mermaid
sequenceDiagram
    participant B as 買家
    participant O as ordering
    participant R as Redis
    participant C as catalog
    participant I as inventory
    participant D as mercato_ordering
    B->>O: POST /api/v1/checkouts（Idempotency-Key）
    O->>O: 身分、權限、輸入檢查（401、403、400）
    O->>D: 查鍵
    alt 鍵已存在
        O-->>B: 依 4.1 的表回應、等待或接手
    else 新的鍵
        O->>R: 限流，最多等 100 毫秒，故障時放行
        alt 超過限制
            O-->>B: 429，鍵沒有綁定
        end
        O->>D: 交易一：新增請求與租約，綁定內容
    end
    O->>C: findSkus（一次查全部）
    alt 有不可購買的品項，或價格不同
        O->>D: 確認租約，保存固定結果
        O-->>B: 409 ITEM_UNAVAILABLE 或 PRICE_CHANGED
    end
    O->>D: 交易二：確認租約，新增工作階段（品項快照、付款期限）
    O->>I: reserve（沒有外層交易）
    alt 缺貨
        O->>D: 交易三：確認租約，作廢並釋放，保存固定結果
        O-->>B: 409 OUT_OF_STOCK
    else 已預留
        rect rgb(240, 250, 240)
            Note over O,D: 交易三：建單
            O->>D: 鎖請求列，確認 lease_token
            O->>D: 鎖工作階段，確認 OPEN 且現在早於付款期限
            O->>D: 訂單、明細、收件資訊、首筆歷程
            O->>D: 工作階段改 ORDERED，保存 201 結果
            O->>D: 寫 mercato.order.created
        end
        O-->>B: 201
    end
```

* **付款期限在預留前算好**：工作階段的 `created_at` 是起點，期限是起點加 15 分鐘。訂單的兩個欄位直接沿用，因此永遠符合「期限 = 建單時間 + 15 分鐘」，`inventory` 收到的也是同一個值。
* **價格與名稱以工作階段的快照為準**。檢查通過後才改價或下架，不影響這次結帳。
* `reserve` 呼叫時沒有外層交易，庫存列鎖在它自己的交易結束時就放開。
* 不讀取購物車，品項以請求為準。

### 4.3 每個中斷點的結果

| 中斷的位置 | 留下的狀態 | 30 秒後同鍵重送 | 買家不再重送 |
| ----- | ----- | ----- | ----- |
| 1. 綁定鍵後 | 請求，沒有工作階段 | 接手，從可購買檢查開始 | 沒有影響 |
| 2. 建立工作階段後、預留前 | `OPEN`，沒有預留 | 2 分鐘內沿用原編號、價格與期限，直接預留 | 沒有影響。`OPEN` 列沒有作用 |
| 3. 預留後、建單前 | `OPEN`，預留 `HELD` | 2 分鐘內沿用，`reserve` 回 `ALREADY_RESERVED` 後建單；超過則作廢、釋放並重新檢查 | 庫存由孤兒掃描釋放（建立超過 45 分鐘，且超過期限 30 分鐘） |
| 4. 建單交易提交前 | 同 3，交易已回滾 | 同 3 | 同 3 |
| 5. 提交後、回應前 | 訂單與 201 結果都已保存 | 立即回 201，不必等租約 | 訂單正常，逾時未付款會自動釋放 |
| 6. 補償途中 | 作廢與釋放在同一交易，只會全部成功或全部沒做 | 已作廢：重新檢查，用新編號。沒做：同 3 | 已作廢：沒有占用。沒做：同 3 |

**證明沒有「有訂單沒庫存」**

建單交易提交時，必定同時成立：請求列與工作階段都被鎖住、`lease_token` 是自己的、工作階段是 `OPEN`、現在早於付款期限，而且同一次執行已得到 `RESERVED` 或 `ALREADY_RESERVED`。能放掉這筆預留的只有三種動作：

1. **補償**：把 `OPEN` 改成 `VOIDED` 與 `release` 在同一交易，而且要先鎖同一個工作階段。它與「`OPEN` 改成 `ORDERED`」只有一個能成立，所以看到 `OPEN` 就代表還沒有釋放過。
2. **孤兒掃描**：只處理超過付款期限 30 分鐘的預留，建單則必須早於期限，兩者至少相差 30 分鐘，不會重疊。前提是各實例的時鐘誤差遠小於 30 分鐘。
3. **訂單自己的轉換**：逾時、取消才會釋放，那時訂單已經不是待付款或已付款。

三種都不可能在建單之前發生，所以訂單成立時庫存必定還在。反過來，有庫存沒訂單的情況會由補償、接手或孤兒掃描收斂。

### 4.4 接手與補償

```mermaid
sequenceDiagram
    participant A as 原執行者（變慢）
    participant B as 接手者
    participant D as mercato_ordering
    participant I as inventory
    A->>D: 取得租約 A，建立工作階段
    A->>I: reserve 成功
    Note over A: 停住超過 30 秒
    B->>D: 鎖請求列，租約已到期，換成租約 B
    alt 工作階段未滿 2 分鐘
        B->>I: reserve 回 ALREADY_RESERVED
        B->>D: 建單，保存 201
    else 已滿 2 分鐘
        rect rgb(255, 245, 235)
            Note over B,I: 同一個交易
            B->>D: 確認租約 B、沒有訂單，標記 VOIDED
            B->>I: release
        end
        B->>B: 從可購買檢查開始，使用新的 checkout_id
    end
    A->>D: 恢復執行，要建單或補償
    D-->>A: 租約不是 A，拒絕
    A->>D: 改為等待並讀取結果
    Note over A,B: 兩個請求得到相同的回應
```

**作廢的規則**

* 步驟固定：鎖請求列 → 確認 `lease_token` → 鎖工作階段 → 確認不是 `ORDERED` → 標記 `VOIDED` → 呼叫 `inventory.release` → 清空請求的 `checkout_id` 與租約，或寫入固定結果 → 提交。
* 若是同一持有者要接著重新檢查（例如接手逾 2 分鐘的工作階段，或首次遇到 `CHECKOUT_CLOSED` 後重試），作廢時保留 `lease_token` 與 `lease_until`，只清空 `checkout_id`，讓同一持有者直接建立新的工作階段。
* `release` 透過 savepoint 加入這個交易，不是另外提交。
* **任何作廢都要呼叫 `release`，缺貨也一樣**。缺貨時雖然沒有預留，但 `release` 會留下空的 `RELEASED` 紀錄。否則變慢的舊執行者可能在補貨後才呼叫 `reserve`，占住一筆沒有人要的庫存。
* **建單時已到付款期限**（`now >= payment_deadline_at`）：不建立訂單，直接補償作廢並釋放庫存，回 `500`。
* **建單結果不明**（提交時斷線）也走同一個流程，不可直接釋放。鎖請求列時會等舊連線結束，接著就能看到訂單到底有沒有成立；已成立就回保存的 201。
* 補償失敗（例如資料庫中斷）時不再重試，租約到期後由重送者接手，沒有人重送就由孤兒掃描處理。

**`reserve` 的結果**

| 結果 | 處理 |
| ----- | ----- |
| `RESERVED`、`ALREADY_RESERVED` | 建單 |
| `OUT_OF_STOCK` | 作廢，固定 `409 OUT_OF_STOCK` |
| `CHECKOUT_CLOSED` | 通常是自己已失去租約：改為等待結果。租約仍是自己的，代表被其他途徑釋放：作廢（保留租約、只清 `checkout_id`）後換新編號，只重試一次；若連續兩次皆為 `CHECKOUT_CLOSED`，作廢並回 `503` |
| `LINES_MISMATCH` | 不應發生：作廢，寫 `ERROR`，回 `500` |
| 例外或逾時 | 結果不明：作廢並釋放，回 `503` |

**時間預算**：查商品 5 秒、預留 10 秒、建單 10 秒，合計小於租約 30 秒，正常情況不會在執行中被接手。就算超過，也只是白做，不會出錯。

**2 分鐘**（可設定）從工作階段建立時起算。沿用太舊的工作階段，買家會拿到一張快到期的訂單。

### 4.5 限流

每位買家每分鐘 10 次（可設定、可關閉），以**不同的鍵**計次。

* 鍵名 `mercato:ratelimit:checkout:{buyerId}`，用 Redis 有序集合保存 60 秒內的冪等鍵，以 Lua 一次完成清除過期、判斷與加入。
* 鍵已在集合內就放行，不再計次。否則 20 個同鍵的首次請求同時到達時，每個都查不到鍵，會把自己擋成 `429`。
* 超過限制的鍵不加入集合，也不綁定內容，所以同一時間窗內重送仍是 `429`。
* 連線與指令逾時合計最多 100 毫秒；逾時、斷線或錯誤一律放行，並遞增 `mercato_ordering_rate_limit_bypassed_total`。使用專屬的連線設定，斷線時直接失敗，不排隊等待重連。

### 4.6 輸入規則

| 欄位 | 規則 |
| ----- | ----- |
| `items` | 1 至種類上限（預設 50），`skuId` 不重複 |
| `items[].skuId` | `[A-Za-z0-9_-]{1,64}` |
| `items[].quantity` | JSON 整數，1 至件數上限（預設 99） |
| `items[].expectedPriceMinor` | **必填**，JSON 整數，大於 0。P0 不收 `expectedPriceVersion` |
| `recipient.name` | 去除前後空白後 1 至 50 個 Unicode 字元，不可有控制字元 |
| `recipient.phone` | 只收台灣手機。全形轉半形，移除空白與連字號，`+886` 改為 `0`，結果必須符合 `09` 加 8 位數字 |
| `recipient.address` | 去除前後空白後 5 至 200 個字元，不可有控制字元。單一欄位，不拆縣市 |

* 任何一項不符就回 `400`，不截斷、不自動修正內容。錯誤說明只寫欄位與原因，**不可回顯輸入的值**。
* 多送的金額或身分欄位忽略，不影響結果。價格改了又改回來視為沒變。
* P0 全部品項必須屬於同一個賣家；不同時代表資料錯誤，回 `500` 並寫 `ERROR`。

## 五、付款裁決

### 5.1 裁決表

「及時」指 `first_confirmed_at <= payment_deadline_at + 30 分鐘`，剛好等於也算。依序檢查，第一個符合的生效。

| # | 情況 | 結果 | 訂單 | 同交易寫出 |
| :-----: | ----- | ----- | ----- | ----- |
| 0 | 這個 `paymentId` 已裁決過 | 略過，維持原裁決 | 不變 | 無 |
| 1 | 已有另一筆有效付款 | 退款 `DUPLICATE_PAYMENT` | 不變 | `request_refund` |
| 2 | 訂單 `CANCELLING` 或 `CANCELLED` | 退款 `ORDER_CANCELLED` | 不變 | `request_refund` |
| 3 | 不及時，訂單 `PENDING_PAYMENT` | 退款 `LATE_PAYMENT` | 轉 `EXPIRED` | `release_reservation`、`request_refund` |
| 4 | 不及時，訂單 `EXPIRED` | 退款 `LATE_PAYMENT` | 不變 | `request_refund` |
| 5 | 及時，`PENDING_PAYMENT` | **成立** | 轉 `PAID` | `commit_reservation` |
| 6 | 及時，`EXPIRED`，重新保留成功 | **成立** | 轉 `PAID` | 無 |
| 7 | 及時，`EXPIRED`，缺貨 | 退款 `OUT_OF_STOCK` | 不變 | `request_refund` |
| 8 | 及時，`EXPIRED`，重新保留被拒或查無預留 | 退款 `STOCK_NOT_RECOVERABLE`，寫 `ERROR` | 不變 | `request_refund` |

* **第 2 列實際上只有待付款直接取消的 `CANCELLED` 會走到**。`CANCELLING` 一定已有有效付款，同一筆付款先落在第 0 列，另一筆付款先落在第 1 列（`DUPLICATE_PAYMENT`）。第 2 列仍寫上 `CANCELLING`，作為防護。
* `PAID` 之後的狀態一定已有有效付款，所以落在第 1 列。沒有有效付款卻已付款，代表資料錯誤，轉 `FAILED`。
* **被拒絕的付款不占用 `settled_payment_id`**。例如第一筆因缺貨退款，之後補貨，第二筆仍在寬限期內就能成立。
* **為什麼要有 `payment_decisions`**：Inbox 只能擋同一個 `eventId`。Webhook 與主動查單若各發一個事件，第一個可能因缺貨要求退款，第二個到達時剛好補貨，就會變成「已退款又已付款」。以 `payment_id` 為主鍵後，第二個事件只會看到既有裁決。
* **不裁決的情況**：查無這個 `checkoutId` 或訂單、金額或幣別與訂單不符、同一 `paymentId` 曾屬於別的結帳、內容不合格式。一律以 `NonRetryableEventException` 轉 `FAILED` 並告警，不寫裁決、不改訂單，查明後再重送。

### 5.2 裁決流程

```mermaid
sequenceDiagram
    participant P as payment
    participant R as Outbox Relay
    participant O as ordering 消費者
    participant D as mercato_ordering
    participant I as inventory
    P->>R: 付款成功（paymentId、金額、firstConfirmedAt）
    rect rgb(240, 250, 240)
        Note over R,I: 一個交易，一起提交或一起回滾
        R->>O: 投遞
        O->>D: 設定等鎖與單句逾時
        O->>D: Inbox 去重（同一 eventId 就結束）
        O->>D: 鎖工作階段，讀 settled_payment_id
        O->>D: 查 payment_decisions（同一 paymentId 就結束）
        O->>D: 鎖訂單，核對金額與幣別
        opt 訂單已逾時且付款及時
            O->>I: reacquire（savepoint）
        end
        O->>D: 寫入裁決
        alt 成立
            O->>D: settled_payment_id（條件 IS NULL）、訂單轉 PAID、歷程
            O->>D: 原本待付款時寫 commit_reservation
        else 退款
            O->>D: 寫 request_refund
        end
    end
    R-->>P: 退款指令（只有 payment 訂閱）
```

`first_confirmed_at` 由 `payment` 在首次確認時寫入，隨事件帶來。`ordering` 只拿來判斷並存入裁決與 `paid_at`，不會改成收到事件的時間。

### 5.3 寬限期恢復

`reacquire` 加入同一個交易，所以 Inbox、裁決、庫存、訂單與有效付款五者同進退。

```mermaid
sequenceDiagram
    participant T as 逾時掃描
    participant O as ordering 消費者
    participant D as mercato_ordering
    participant I as inventory
    T->>D: 訂單轉 EXPIRED，寫 release_reservation
    Note over O: 期限後 30 分鐘內確認的付款到達
    O->>D: BEGIN，Inbox、鎖工作階段與訂單
    O->>I: reacquire(checkoutId)
    alt 仍是 HELD（釋放指令還沒到）
        I-->>O: 直接轉 COMMITTED
        O->>D: 裁決成立，訂單 PAID，COMMIT
        Note over I: 遲到的釋放指令看到 COMMITTED，不動作
    else 已 RELEASED，庫存足夠
        I-->>O: 重新扣回，轉 COMMITTED
        O->>D: 裁決成立，訂單 PAID，COMMIT
    else 缺貨
        I-->>O: OUT_OF_STOCK，只回滾庫存部分
        O->>D: 裁決退款，寫 request_refund，COMMIT
    end
```

不再另外送 `commit_reservation`，因為 `reacquire` 已直接到 `COMMITTED`。

**情境 C（恢復途中當機）如何成立**：扣庫存與改訂單在同一個交易，不存在「扣了庫存但還沒改訂單」的中間狀態。中斷時全部回滾，事件仍在 Outbox；重啟後重送同一事件，用的是事件裡不變的 `first_confirmed_at`，所以過了寬限期仍判定為及時，結果是 `PAID`、只扣一次。回滾到重啟之間庫存若被別人買走，結果是缺貨退款，同樣不會「付了款卻沒庫存」或「退了款卻占著庫存」。

**P2 拆服務後**改成兩段：先遠端呼叫 `reacquire`，再用本地交易寫 Inbox、裁決與訂單。中間當機時事件會重送，`reacquire` 對 `COMMITTED` 回成功而不重複扣，第二段再補完。這段期間訂單停在 `EXPIRED`，不能取消，同一結帳的其他付款也排在同一分區後面，所以不會有人搶先改變結果。

### 5.4 退款完成

| 情況 | 處理 |
| ----- | ----- |
| 是有效付款，訂單 `CANCELLING` | 轉 `CANCELLED`，寫歷程 |
| 是有效付款，訂單已 `CANCELLED` | 不動作 |
| 裁決為退款（重複、過晚、缺貨、取消後才付款） | 不改訂單，算處理完成 |
| 沒有裁決、金額不符，或有效付款被退但訂單不在取消中 | `NonRetryableEventException` 轉 `FAILED` 並告警 |

第三種若也推進訂單，多付那筆先退完時，訂單就會在真正的退款完成前顯示為已取消。退款失敗或轉人工時 `payment` 不發事件，訂單維持 `CANCELLING`。

## 六、取消、履約與排程

### 6.1 取消撞出貨

```mermaid
sequenceDiagram
    participant B as 買家
    participant S as 後台
    participant O as 狀態機服務
    participant D as orders
    participant X as Outbox
    par 同時到達
        B->>O: 取消（必填原因）
    and
        S->>O: 出貨（物流商、單號）
    end
    O->>D: 兩者都要鎖同一列，一個先取得
    alt 取消先取得
        O->>D: PREPARING 轉 CANCELLING，寫歷程
        O->>X: cancel_restock、request_refund
        O-->>B: 200，CANCELLING
        O->>D: 出貨取得鎖，看到 CANCELLING
        O-->>S: 409，寫拒絕紀錄與 DENIED 審計
    else 出貨先取得
        O->>D: PREPARING 轉 SHIPPED，寫歷程與審計
        O-->>S: 200，SHIPPED
        O->>D: 取消取得鎖，看到 SHIPPED
        O-->>B: 409，寫拒絕紀錄，不回補、不退款
    end
```

* **原因一律必填**，包含待付款的訂單：去除前後空白後 5 至 500 個 Unicode 字元，不可有控制字元，不截斷。買家按下取消的同時付款剛好成立，訂單會從待付款變成已付款；若只有已付款才要原因，這個請求就會失敗。
* 買家只看得到自己填的原因。後台取消時，買家看到「由平台取消」，不含原因與員工身分。
* 退款金額等於有效付款的全額。買家收到 `200` 代表取消已成立，退款另外進行。

### 6.2 逾時

```mermaid
sequenceDiagram
    participant J as 逾時掃描（專屬執行緒）
    participant D as orders
    participant X as Outbox
    participant I as inventory
    loop 每批 100 筆，直到沒有到期的訂單
        J->>D: 取出待付款且已到期的編號（不加鎖）
        loop 逐筆，各一個交易
            J->>D: 重新確認條件並鎖定，SKIP LOCKED
            alt 已付款、已取消，或正被別人處理
                J->>J: 略過
            else 仍是待付款
                J->>D: 轉 EXPIRED，寫歷程
                J->>X: release_reservation
            end
        end
    end
    X-->>I: release
```

### 6.3 排程設定

| 設定 | 預設 | 理由 |
| ----- | :-----: | ----- |
| `mercato.ordering.expiry-scan.interval` | 10 秒 | 逾時越久，庫存被占用越久。查詢走部分索引，50 萬張訂單時約 0.05 毫秒，頻率高也沒有負擔 |
| `mercato.ordering.auto-complete.interval` | 10 分鐘 | 期限是 7 天，差幾分鐘沒有影響 |
| 每批筆數 | 100 | 與孤兒掃描相同 |
| `mercato.ordering.auto-complete.after` | 7 天 | PRD |

* 各用自己的單執行緒 `ThreadPoolTaskScheduler`，不使用共用的 `@Scheduled` 執行緒，否則會和 Outbox Relay 互相拖延。
* 以 `(到期時間, order_id)` 往後翻頁，失敗的那一筆留到下一輪，不會擋住後面的。單筆失敗只寫 `WARN` 與指標。
* 多個實例可以同時執行：重新確認條件時狀態已變就略過。
* 條件使用傳入的 `:now`，不用 `NOW()`。自動完成的轉換與買家確認收貨走同一個狀態機，兩者同時發生只會生效一次。

### 6.4 `CheckoutOrderLookup`

實作 `inventory.api` 定義的介面（[庫存 4.4](inventory.md#44-孤兒預留掃描)），一句 SQL 查一批。

| 訂單 | 回傳 |
| ----- | ----- |
| `PENDING_PAYMENT`、`CANCELLING`、`CANCELLED`、`EXPIRED` | 同名狀態 |
| `PAID`、`PREPARING`、`SHIPPED`、`DELIVERED`、`COMPLETED` | `PAID` |
| 沒有訂單，包含只有工作階段、已作廢、完全沒有紀錄 | `NOT_FOUND` |

* **每個傳入的編號都要有結果**。查詢失敗丟例外，不可回 `NOT_FOUND` 或空的結果。
* 有工作階段但沒有訂單仍可能正在建單，但孤兒掃描只處理超過期限 30 分鐘的預留，那時建單已不可能成立。

## 七、契約

### 7.1 `ordering.api`

```java
/** Read-only view for payment. Empty when no order exists for the checkout. */
Optional<CheckoutForPayment> findCheckoutForPayment(String checkoutId);

public record CheckoutForPayment(
        String checkoutId, String buyerId, long amountMinor, String currency,
        Instant paymentDeadlineAt, PaymentEligibility eligibility) {}

public enum PaymentEligibility { PAYABLE, DEADLINE_PASSED, ALREADY_PAID, CLOSED }
```

| 結果 | 條件 |
| ----- | ----- |
| `PAYABLE` | `PENDING_PAYMENT`，現在不晚於付款期限 |
| `DEADLINE_PASSED` | `PENDING_PAYMENT` 但已過期限，或 `EXPIRED` |
| `ALREADY_PAID` | `PAID`、`PREPARING`、`SHIPPED`、`DELIVERED`、`COMPLETED` |
| `CLOSED` | `CANCELLING`、`CANCELLED` |

* `payment` 自行比對 `buyerId`，不符時對外回 `404`。金額一律以這裡為準。
* 只反映查詢當下。查完到扣款之間仍可能逾時或取消，由裁決處理，所以 `payment` 不必鎖訂單。
* 不含收件資訊與品項。

### 7.2 訂單建立事件

`mercato.order.created`，topic `mercato.order.events.v1`，P0 唯一的訂單事件。每張訂單恰好一筆，與建單同一交易。其他狀態事件等有消費者再加。

| 欄位 | 內容 |
| ----- | ----- |
| `aggregateType`、`aggregateId`、`aggregateVersion` | `order`、訂單編號、1 |
| `partitionKey`、`checkoutId` | 結帳編號 |
| `idempotencyKey` | `{orderId}:v1:created` |
| `data.orderId`、`data.orderNo` | 內部編號與對外單號 |
| `data.customerId` | 買家 Token 的 `sub`，等於資料庫的 `buyer_id` |
| `data.currency`、`data.totalAmountMinor` | 應付金額 |
| `data.items[]` | `skuId`、`quantity`、`unitPriceMinor`，同一 SKU 只出現一次 |
| `data.expiresAt` | 付款期限 |

[購物車 5.5](cart.md#55-模組五必須提供) 的七點全部符合：第 1 至 4 點如上表；第 5 點的契約檔為 `order-created.v1.schema.json`；第 6 點見 [PR 切法](#十四後端-pr-切法)；第 7 點由下一節的獨立 topic 解決。

### 7.3 退款指令

`mercato.payment.request_refund`，topic `mercato.payment.commands.v1`，只有 `payment` 訂閱。

| 欄位 | 內容 |
| ----- | ----- |
| `aggregateType`、`aggregateId`、`aggregateVersion` | `payment`、`paymentId`、1。一筆付款最多一個退款指令；多付或過晚付款退款時訂單版本不一定變，所以不掛訂單 |
| `partitionKey`、`checkoutId` | 結帳編號 |
| `idempotencyKey` | `{paymentId}:refund` |
| `data.checkoutId`、`data.orderId`、`data.paymentId` | 對象 |
| `data.amountMinor`、`data.currency` | 該筆付款的全額 |
| `data.reasonCode` | `ORDER_CANCELLED`、`DUPLICATE_PAYMENT`、`LATE_PAYMENT`、`OUT_OF_STOCK`、`STOCK_NOT_RECOVERABLE` |

* 一筆付款只會有一個退款指令：被拒的付款只在裁決時寫一次；有效付款只在進入 `CANCELLING` 時寫一次。Outbox 的唯一鍵是最後防線。
* `payment` 仍要以 `paymentId` 保證最多一筆全額退款，因為指令可能重送。
* 獨立 topic 讓購物車扣減失敗時不會擋住退款，做法與庫存指令相同。topic 名稱加入 `EventTopics.PAYMENT_COMMANDS_V1`。
* 不含取消原因的文字，也不含收件資訊。

### 7.4 付款事件（已確認）

`ordering` 以 consumer group `ordering` 訂閱 `mercato.payment.events.v1`，`partitionKey` 為 `checkoutId`。

| 事件 | `data` 欄位 |
| ----- | ----- |
| `mercato.payment.succeeded` | `paymentId`、`checkoutId`、`amountMinor`、`currency`、`firstConfirmedAt` |
| `mercato.payment.refund_completed` | `refundId`、`paymentId`、`checkoutId`、`amountMinor`、`currency`、`completedAt` |

* 都是 `schemaVersion` 1，欄位必填，編號最長 64，時間為 UTC。多出的欄位忽略。
* `firstConfirmedAt` 是 `payment` 首次確認時寫入的值，同一筆付款的每個事件都要相同。
* 其他類型略過，算處理成功。付款失敗 P0 不發事件。認得的類型但版本不支援，轉 `FAILED`。

兩個事件的名稱與欄位已由[付款設計 12.1](payment.md#121-確認-orderingmd-7374)確認，不再變更。

### 7.5 庫存與商品

| 介面 | 用法 |
| ----- | ----- |
| `catalog.api.findSkus`〔已實作〕 | 一次查全部 SKU。查不到或 `available()` 為 `false` 都算不可購買 |
| `inventory.api.reserve(checkoutId, paymentDeadlineAt, lines)`（B3） | 沒有外層交易時呼叫 |
| `release`、`reacquire`〔已實作〕 | 加入呼叫端的交易，被拒時只回滾庫存部分 |
| `commit_reservation`、`release_reservation`、`cancel_restock`〔已實作〕 | 經 Outbox，`idempotencyKey` 為 `{orderId}:v{version}:commit`、`:release`、`:cancel_restock` |
| `CheckoutOrderLookup`（B6） | 由 `ordering` 實作 |

兩個模組丟出的例外都要在 `ordering` 包成自己的例外。否則 `IllegalArgumentException` 會被共用處理器當成買家輸入錯誤，回成 `400`。

契約檔放在 `mercato-core/contracts/json-schema/`：`order-created`、`payment-request-refund`、`payment-succeeded`、`payment-refund-completed`。發布與消費兩邊的測試都要驗證。

## 八、API

OpenAPI 見 [`ordering-openapi.yaml`](../api/ordering-openapi.yaml)，以下是邊界。所有回應都是 `Cache-Control: no-store`。

### 8.1 端點

| 方法與路徑 | 權限點 | 說明 | 成功 |
| ----- | ----- | ----- | :-----: |
| `POST /api/v1/checkouts` | `checkout:own:create` | 結帳，必帶 `Idempotency-Key` | 201 |
| `GET /api/v1/orders` | `order:own:read` | 自己的清單；篩選 `status`、`orderNo` | 200 |
| `GET /api/v1/orders/{orderId}` | `order:own:read` | 自己的詳情 | 200 |
| `POST /api/v1/orders/{orderId}/cancel` | `order:own:cancel` | `reason` | 200 |
| `POST /api/v1/orders/{orderId}/confirm-receipt` | `order:own:confirm_receipt` | 確認收貨 | 200 |
| `GET /api/v1/admin/orders` | `order:read` | 清單，姓名與手機遮罩；篩選 `status`、`orderNo`、`createdFrom`、`createdTo` | 200 |
| `GET /api/v1/admin/orders/{orderId}` | `order:read` | 詳情，含完整收件資訊 | 200 |
| `POST /api/v1/admin/orders/{orderId}/accept` | `order:ship` | 接單 | 200 |
| `POST /api/v1/admin/orders/{orderId}/ship` | `order:ship` | `carrier`、`trackingNumber` | 200 |
| `POST /api/v1/admin/orders/{orderId}/deliver` | `order:ship` | 標記送達 | 200 |
| `POST /api/v1/admin/orders/{orderId}/cancel` | `order:cancel` | `reason` | 200 |

* 後台清單的 `createdFrom` 含、`createdTo` 不含；`createdFrom` 晚於 `createdTo` 回 `400`。
* **路徑一律用 `orderId`**。對外單號只用在清單的完全比對查詢，不做前綴或模糊搜尋。查無結果回空清單。
* 分頁沿用 `catalog` 後台清單：`size` 1 至 100、預設 20，以 `created_at`、`order_id` 由新到舊，游標含檢查碼並綁定篩選條件。
* `carrier`、`trackingNumber` 去除前後空白後 1 至 50 個字元；單號限英數字與連字號。
* 每個操作都回目前的訂單狀態與時間，不含收件資訊。不需要 `expectedVersion`，因為每個操作都指定了前置狀態。

### 8.2 結帳

請求：

```json
{
  "items": [{ "skuId": "sku_00981", "quantity": 2, "expectedPriceMinor": 64000 }],
  "recipient": { "name": "王小明", "phone": "0900-000-000", "address": "（收件地址）" }
}
```

201 回應，重送時相同：

```json
{
  "checkoutId": "chk_019403f08a1b70007001",
  "orderId": "ord_019403f08a1b70008123",
  "orderNo": "ORD-20261226-7K3M9Q",
  "currency": "TWD",
  "subtotalMinor": 128000,
  "shippingFeeMinor": 0,
  "discountAmountMinor": 0,
  "totalAmountMinor": 128000,
  "createdAt": "2026-12-26T13:45:12.345Z",
  "paymentDeadlineAt": "2026-12-26T14:00:12.345Z"
}
```

`checkoutId` 供發起付款使用。目前狀態請查訂單詳情。

### 8.3 查詢內容

| 內容 | 買家清單 | 買家詳情 | 後台清單 | 後台詳情 |
| ----- | :-----: | :-----: | :-----: | :-----: |
| 編號、單號、狀態、金額、時間 | ✓ | ✓ | ✓ | ✓ |
| 品項 | 第一項與總種類數 | 全部 | 總種類數 | 全部 |
| 收件資訊 | – | 完整 | 遮罩的姓名與手機，沒有地址 | 完整 |
| 物流商與單號 | – | ✓ | – | ✓ |
| 狀態歷程 | – | 狀態與時間 | – | 含操作者、原因 |
| 取消資訊 | – | `cancelledBy`（`BUYER`、`PLATFORM`）與自己填的原因 | – | 完整 |
| 買家編號 | – | – | ✓ | ✓ |

* 買家詳情含 `checkoutId`，供發起付款使用。
* **後台清單在查詢時就不讀地址**，遮罩在後端完成，不可交給前端。
* 詳情的 `status`、`paymentDeadlineAt` 供前端決定能否付款，但以 `payment` 的回應為準。

### 8.4 遮罩規則

| 輸入 | 規則 | 範例 |
| ----- | ----- | ----- |
| 含漢字，三個字以上 | 第一個字、`○`、最後一個字 | `王小明` → `王○明`、`歐陽小明` → `歐○明` |
| 含漢字，兩個字 | 第一個字、`○` | `王明` → `王○` |
| 含漢字，一個字 | 全部遮罩 | `王` → `○` |
| 不含漢字 | 每個單字留第一個字母，加 `***` | `John Smith` → `J*** S***` |
| 手機 | 前四碼與後三碼 | `0912-***-678` |

以 Unicode 字元計算，不以 `char` 計算。不透露姓名長度，所以中間一律只用一個 `○`。

### 8.5 對外單號

`ORD-YYYYMMDD-XXXXXX`。

* 日期是建單時間的**台北日期**，不是 UTC。
* 六碼用 `SecureRandom` 從 30 個字元 `23456789ABCDEFGHJKMNPQRSTVWXYZ` 產生，排除易混淆的 `0 O 1 I L U`。每天有 7.29 億種組合，看不出訂單量。
* 以 `INSERT ... ON CONFLICT (order_no) DO NOTHING` 寫入。插入 0 列就重產，最多 5 次，交易不會因唯一鍵而失敗。只指定 `order_no`，其他唯一鍵衝突仍會報錯。
* 一天一萬張訂單時，單次撞號機率約七萬分之一；連續 5 次幾乎不可能，發生時代表亂數有問題，作廢後回 `500`。

### 8.6 錯誤碼

格式照 `mercato.md` 第六節。依 `401 → 403 → 400 → 404 → 409` 回第一個；`503`、`500` 在哪一步故障就在哪一步回應。

| 狀態與 `code` | 觸發條件 | `details` |
| ----- | ----- | ----- |
| `401 UNAUTHENTICATED` | 沒登入或 Token 無效 | – |
| `403 FORBIDDEN`、`ACCOUNT_NOT_ACTIVE` | 沒有權限點、用錯 realm、帳號非 `ACTIVE` | – |
| `400 INVALID_REQUEST` | 輸入不合規則，缺少 `Idempotency-Key` | 欄位與原因，不含輸入值 |
| `404 NOT_FOUND` | 訂單不存在，或不是本人的 | – |
| `409 IDEMPOTENCY_KEY_CONFLICT` | 同鍵不同內容 | – |
| `409 CHECKOUT_IN_PROGRESS` | 等待 5 秒仍未完成，或等待者過多。附 `Retry-After` | – |
| `429 RATE_LIMITED` | 超過限流。附 `Retry-After` | – |
| `409 ITEM_UNAVAILABLE` | 有不可購買的品項 | `items: [{ skuId }]` |
| `409 PRICE_CHANGED` | 有價格不同的品項 | `items: [{ skuId, expectedPriceMinor, currentPriceMinor, currency }]` |
| `409 OUT_OF_STOCK` | 缺貨 | `items: [{ skuId, requestedQty }]`，不含可售數量 |
| `409 INVALID_STATUS_TRANSITION` | 轉換表不允許 | `currentStatus`、`action`（`CANCEL`、`ACCEPT`、`SHIP`、`DELIVER`、`CONFIRM_RECEIPT`） |
| `503 SERVICE_UNAVAILABLE` | `catalog`、`inventory` 或資料庫故障、等鎖逾時 | – |
| `500 INTERNAL_ERROR` | 未預期的錯誤，或提交時斷線 | – |

* 三種結帳 `409` 依表中順序檢查，一次只回一種，但列出該種的全部品項，依 `skuId` 排序。
* 結帳可以用**同一把鍵**重試：`409 CHECKOUT_IN_PROGRESS`、`429`、`500`、`503`、連線中斷。其他 `409` 確認後要換新的鍵。
* 操作訂單的 `500` 或斷線代表結果不明，先重新查詢再決定。重送取消、接單等操作是安全的。
* `ordering` 用自己的例外處理器，做法與 `catalog` 後台相同，不讓 `iam` 認識訂單的錯誤。

## 九、交易、鎖與逾時

**鎖順序**：`checkout_requests` → `checkout_sessions` → `orders`（多筆時依 `order_id`）→ 庫存的 `reservation` → `stock`（依 `sku_id`）→ Outbox 的分區鎖。

| 交易 | 依序取得的鎖 |
| ----- | ----- |
| 綁定鍵、接手、放掉租約、建立工作階段、保存固定結果 | 請求 |
| `reserve`（自己的交易） | 預留 → 庫存 |
| 建單 | 請求 → 工作階段 → 新訂單 → Outbox（訂單事件） |
| 作廢與補償 | 請求 → 工作階段 → 預留 → 庫存 |
| 付款裁決 | Inbox → 工作階段 → 訂單 → 預留 → 庫存 → Outbox |
| 退款完成 | Inbox → 訂單 |
| 取消、履約、確認收貨、逾時、自動完成 | 訂單 → Outbox |
| 庫存指令消費者〔已實作〕 | Inbox → 預留 → 庫存 |
| 孤兒掃描 | 預留 → 庫存，反查訂單時不持有鎖 |

**不會死鎖**：每個交易都只依這個順序往後取得鎖，不可能形成互相等待的環。另外三個容易漏掉的點：

* **Inbox** 是每個消費者交易的第一步，等待同一事件時還沒有持有其他鎖。
* **單號唯一鍵**：一個交易成功插入一個單號後就不再嘗試別的，所以等別人的單號時，自己手上沒有單號。
* **Outbox 的分區鎖**最後才取得。同一交易寫多個 topic 時，依 topic 名稱排序：`mercato.inventory.commands.v1` → `mercato.order.events.v1` → `mercato.payment.commands.v1`，與 Outbox 補建分區的順序一致。

| 逾時 | 數值 | 範圍 |
| ----- | ----- | ----- |
| 等鎖 | `SET LOCAL lock_timeout = '3s'` | 每個寫入交易 |
| 單句 SQL | `SET LOCAL statement_timeout = '5s'` | 寫入交易與查詢 |
| 整筆交易 | 10 秒 | 同[庫存 5.3](inventory.md#53-交易鎖與逾時) |

* 事件消費者要在呼叫 `InboxGuard` **之前**設定逾時。
* 隔離等級是 `READ COMMITTED`，取得鎖後的查詢要看到最新資料。
* 交易內不呼叫外部網路，也不呼叫 `reserve`。`reacquire` 與 `release` 是同一個資料庫內的操作，可以加入。
* 提交前的等鎖逾時或資料庫錯誤回 `503`；**提交當下斷線回 `500`**，因為可能已經提交。結帳例外：先依 [4.4](#44-接手與補償) 查清楚，已建單就回 201。
* 接手時等請求列的鎖逾時，代表有人正在處理，繼續等待，最後回 `409 CHECKOUT_IN_PROGRESS`，不回 `503`。

## 十、權限、審計與個資

### 10.1 權限點

程式裡已有六個：`checkout:own:create`、`order:own:read`、`order:own:cancel`（`BUYER`），`order:read`、`order:ship`、`order:cancel`（`SUPER_ADMIN`、`OPS_ADMIN`）。PRD 原本寫的兩個 `ordering:` 開頭的權限點不存在，已更正。

新增 `order:own:confirm_receipt`，不是保留權限，指派給 `BUYER`。需要修改：

| 檔案 | 內容 |
| ----- | ----- |
| `iam/V5__add_order_confirm_receipt_permission.sql` | 比照 V4，新增權限與角色指派，可重複執行 |
| `iam.api.Permissions`、`TokenRolePermissions` | 常數與 `BUYER` 對照 |
| `AuditFieldFilter` | `order` 的欄位白名單，見下節 |
| `IamSchemaMigrationTest`、`TokenRolePermissionsTest`、`AuditFieldFilterTest`，以及 `app` 內列出全部權限的測試 | 同步預期值 |
| [`iam.md` 7.1](iam.md#71-角色與權限矩陣)、[`db-schema.md`](../iam/db-schema.md) | 權限矩陣與種子資料 |
| [`iam-openapi.yaml`](../api/iam-openapi.yaml) 與 `mercato-web/packages/api-client/src/generated/iam.ts` | `GET /api/v1/me` 的權限範例，重新產生前端型別 |

買家身分只取自 Token。每個查詢與操作都把 `buyer_id` 放進條件，查不到就是 `404`，不先查再比對。

### 10.2 審計

只記錄後台操作，做法與 `catalog` 後台相同：成功與訂單同一交易；`404`、`409` 回滾後以獨立交易寫 `DENIED`；`403` 由 `iam` 既有機制處理。

| 欄位 | 內容 |
| ----- | ----- |
| `action` | `ORDER_ACCEPT`、`ORDER_SHIP`、`ORDER_DELIVER`、`ORDER_CANCEL` |
| `resource_type`、`resource_id` | `order`、`orderId` |
| 前後狀態（白名單） | `status`、`version`、`carrier`、`trackingNumber` |
| `reason` | 取消原因；其他操作沒有 |
| `metadata` | `orderNo`；被拒時加 `code`、`currentStatus` |

重複操作（200 但沒有變更）、`400` 與查詢不寫。買家自己的操作記在狀態歷程，不寫審計。

### 10.3 個資

* 收件資訊的 record 與請求物件都要覆寫 `toString`，不輸出內容。輸入錯誤的日誌只寫欄位名稱。
* 內容雜湊含收件資訊，不寫進日誌。
* 取消原因是自由文字，會存入不可修改的歷程與審計。畫面要提醒不要填個人資料。
* 測試要用可辨識的假資料結帳，再搜尋日誌、Outbox、審計、裁決與固定結果，確認都找不到。

## 十一、共用的數量上限

種類與件數上限由購物車、結帳、庫存三處檢查，必須是同一組數字。

| 設定 | 預設 | 範圍 |
| ----- | :-----: | ----- |
| `mercato.purchase-limits.max-distinct-skus` | 50 | 1–100 |
| `mercato.purchase-limits.max-qty-per-sku` | 99 | 1–999 |

* **歸屬在 `app` 的 `application.yml`**，不屬於任何模組。`cart`、`ordering` 與 `inventory` 各自用自己的設定 record 綁定同一個前綴，因此不互相依賴。
* 程式內不寫預設值，缺少或超出範圍就啟動失敗。否則各模組的預設值改得不一致時不會有人發現。
* `app` 加一個測試，確認三個模組讀到相同的值。
* `cart.md` 原本命名為 `mercato.cart.*`，尚未實作，本 PR 改為共用名稱。庫存 B3 若先以固定的 99 實作，由 OR4 改讀這個設定；在那之前不可調高上限。

## 十二、觀測

買家、訂單、結帳、付款、SKU 編號與單號都不可當標籤，只放在日誌與 Trace。計數器啟動時先以 0 註冊，交易提交後才遞增。

| 指標 | 標籤 | 說明 |
| ----- | ----- | ----- |
| `mercato_ordering_checkouts_total` | `result`：`created`、`item_unavailable`、`price_changed`、`out_of_stock`、`replayed`、`key_conflict`、`in_progress`、`rate_limited`、`failed` | 每個通過輸入檢查的請求一次 |
| `mercato_ordering_checkout_takeovers_total` | `action`：`resumed`、`restarted` | 租約到期後接手 |
| `mercato_ordering_checkout_compensations_total` | `result`：`released`、`already_ordered`、`lease_lost`、`failed` | 建單失敗後的補償 |
| `mercato_ordering_rate_limit_bypassed_total` | 無 | Redis 故障而放行 |
| `mercato_ordering_dependency_failures_total` | `dependency`：`catalog`、`inventory` | 回 `503` |
| `mercato_ordering_transitions_total` | `trigger`（3.2 的代碼） | 成功的轉換 |
| `mercato_ordering_transition_rejections_total` | `action` | 被拒的 API 操作 |
| `mercato_ordering_payment_decisions_total` | `result`：`settled`、`recovered` 與五種退款原因 | 付款裁決 |
| `mercato_ordering_overdue_pending_seconds` | 無 | 最舊一張逾期未處理的待付款訂單，已逾期幾秒 |
| `mercato_ordering_oldest_cancelling_seconds` | 無 | 最久的取消中訂單 |
| `mercato_ordering_scan_last_success_epoch_seconds`、`mercato_ordering_scan_failures_total` | `job`：`expiry`、`auto_complete` | 排程健康度 |
| `mercato_ordering_lock_timeouts_total` | `operation`：`checkout`、`transition`、`payment` | 等鎖逾時 |
| `mercato_outbox_failed_total{topic}`〔已有〕 | 訂單事件、付款指令、付款事件 | 事件轉 `FAILED` |

兩個秒數指標比照 `OutboxBacklogMetrics`：每 30 秒查一次並快取，連續失敗時回 NaN。跨實例取 `max`。

| 告警 | 試跑條件 |
| ----- | ----- |
| 付款相關事件失敗 | 付款事件或付款指令 topic 的 `FAILED` 5 分鐘內增加 ≥ 1。**最優先**，代表有人付了款卻沒有結果 |
| 無法恢復庫存 | `stock_not_recoverable` 5 分鐘內增加 ≥ 1 |
| 逾時掃描停擺 | 最舊逾期 > 120 秒，持續 5 分鐘 |
| 補償失敗 | `failed` 5 分鐘內增加 ≥ 1 |
| 取消遲未完成 | 最久的取消中訂單超過 24 小時 |
| 限流失效 | 放行 5 分鐘內增加 ≥ 10 |
| 結帳 5xx | 5 分鐘內超過 1%，且請求數 ≥ 100 |
| 寬限期缺貨退款 | 1 小時內增加 ≥ 5，只通知 |
| 異常操作 | 被拒的轉換 5 分鐘內增加 ≥ 20，只通知 |

都是試跑值，依實際流量校準。

## 十三、後續階段

**P1**

* 運費與優惠券：金額欄位已預留。內容雜湊要加入優惠券，版本改為 2。
* 地址簿只在前端帶入，訂單仍存快照。物流 Webhook 走同一個狀態機，新增操作者類型。
* 帳號註銷前的檢查：實作 `iam` 的 `AccountDeactivationCheck`，查未完成的訂單；收件資訊的保存期限與刪除一起決定。

**P2**

* 多賣家拆單：同一工作階段依賣家建多張訂單，付款裁決依 `order_id` 順序鎖定並一起轉換。結帳回應增加訂單清單，`CheckoutOrderLookup` 要合併多張訂單的狀態。
* 部分退款：退款指令的唯一性由「每筆付款一次」改為「每張訂單一次」。
* 拆服務：`reserve` 與 `release` 變成遠端呼叫，補償不能再放在同一交易，要改為先標記作廢、再以重試確保釋放；寬限期恢復改成兩段，見 [5.3](#53-寬限期恢復)。

## 十四、後端 PR 切法

編號用 `OR`，避免與測試案例 O1、O2 混淆。

| 順序 | PR | 內容 | 前置 |
| :-----: | ----- | ----- | ----- |
| OR1 | OpenAPI 與事件契約 | `docs/api/ordering-openapi.yaml`、四份 JSON Schema | 本文件；付款事件已由模組六確認，與 PAY1 共用 |
| OR2 | `iam` 權限與審計白名單 | [10.1](#101-權限點) 的全部檔案 | 無，可與 OR1 同時 |
| OR3 | 資料表、狀態機與逾時掃描 | V2、jOOQ 產生碼、狀態機、歷程、拒絕紀錄、逾時掃描、`ordering.api` 查詢 | 無，可與 OR1 同時 |
| OR4 | 結帳與買家查詢 | 冪等、租約、補償、限流、`order.created`、清單與詳情、共用上限 | OR1、OR3、**庫存 B3**、**購物車 CT4** |
| OR5 | 付款裁決 | 消費者、`payment_decisions`、寬限期恢復、退款指令 | OR4、**模組六的退款指令消費者** |
| OR6 | 取消與退款完成 | 買家取消、後台取消、退款完成事件 | OR2、OR5 |
| OR7 | 後台履約與自動完成 | 後台清單與詳情、遮罩、接單、出貨、送達、確認收貨、自動完成、審計 | OR2、OR4；可與 OR5、OR6 同時 |
| OR8 | 孤兒反查 | `CheckoutOrderLookup` 實作、情境 B 測試 | OR4、**庫存 B6** |
| OR9 | 告警與整體驗收 | Grafana 規則、16 個情境、壓測 | 全部 |

**先後限制的理由**

* **CT4 先於 OR4**：OR4 一開始建單就會寫訂單事件，沒有訂閱者會重試後轉 `FAILED`。
* **OR3 先於 OR4**：結帳開放時就要能自動釋放逾時的庫存。
* **模組六要分兩步**：先上線退款指令消費者，再合併 OR5，最後才開始發付款成功事件。順序顛倒時，第一筆需要退款的付款會沒有人處理；付款事件也會因為沒有訂閱者而失敗。
* **OR6 不晚於 P0 對外開放**：OR5 之後、OR6 之前，已付款的訂單還不能取消。部署 OR6 時先停掉舊版再啟動新版，否則舊版會略過退款完成事件，訂單停在 `CANCELLING`，見[付款設計 12.2](payment.md#122-or6-之前收到退款完成事件會不會遺漏)。
* **孤兒掃描何時可以開啟**（`mercato.inventory.orphan-scan.enabled`）：OR8 已部署並通過情境 B、OR3 的逾時掃描運作正常，而且庫存 B5 的積壓指標已有資料。三者都成立前維持關閉。

每個 PR 都能獨立合併：OR3 沒有對外端點；OR5 在模組六發事件之前不會被觸發。OR4 合併到模組六上線之間，訂單只會逾時或（OR6 之後）取消。

## 十五、需求追溯

| 需求 | 設計位置 | PR |
| ----- | ----- | :-----: |
| `ORD-FR-001` 冪等結帳與價格比對 | [4.1](#41-冪等鍵與租約)、[4.2](#42-流程)、[4.5](#45-限流)、[4.6](#46-輸入規則) | OR1、OR4 |
| `ORD-FR-002` 分離交易與補償 | [4.3](#43-每個中斷點的結果)、[4.4](#44-接手與補償) | OR4、OR8 |
| `ORD-FR-003` 快照、單號、金額 | [2.2](#22-欄位約束與索引)、[8.2](#82-結帳)、[8.5](#85-對外單號) | OR3、OR4 |
| `ORD-FR-004` 付款期限與逾時 | [4.2](#42-流程)、[6.2](#62-逾時)、[6.3](#63-排程設定) | OR3、OR4 |
| `ORD-FR-005` 付款與寬限期 | [第五節](#五付款裁決) | OR5 |
| `ORD-FR-006` 取消與仲裁 | [3.2](#32-轉換表)、[5.4](#54-退款完成)、[6.1](#61-取消撞出貨) | OR6 |
| `ORD-FR-007` 履約與歷程 | [第三節](#三狀態機) | OR3、OR7 |
| `ORD-FR-008` 自動完成與確認收貨 | [6.3](#63-排程設定)、[10.1](#101-權限點) | OR2、OR7 |
| `ORD-FR-009` 查詢、遮罩、審計 | [8.3](#83-查詢內容)、[8.4](#84-遮罩規則)、[第十節](#十權限審計與個資) | OR4、OR7 |
| `ORD-FR-010` 反查與購物車扣減 | [6.4](#64-checkoutorderlookup)、[7.2](#72-訂單建立事件) | OR4、OR8 |
| `ORD-NFR-001` 仲裁與不變量 | [2.4](#24-實測結果)、[3.3](#33-轉換的寫法)、[第九節](#九交易鎖與逾時) | OR3 至 OR9 |
| `ORD-NFR-002` 冪等、重試、限流 | [4.1](#41-冪等鍵與租約)、[4.5](#45-限流)、[5.1](#51-裁決表) | OR4、OR5 |
| `ORD-NFR-003` 可控時間 | [2.2](#22-欄位約束與索引)、[6.3](#63-排程設定) | OR3 至 OR7 |
| `ORD-NFR-004` 觀測與個資 | [10.3](#103-個資)、[第十二節](#十二觀測) | OR4 至 OR9 |
| `ORD-NFR-005` 隔離與擴充 | [1.2](#12-元件與相依)、[第十三節](#十三後續階段) | OR3 |

## 十六、測試重點

整合測試使用 Testcontainers 的真實 PostgreSQL。併發案例判斷最後結果，不限定哪一方勝出。每個案例結束後檢查不變量。

**16 個失敗情境與 R1、R2**

| 情境 | 由什麼保證 | PR |
| ----- | ----- | :-----: |
| 1 搶最後一件 | 庫存條件更新；缺貨作廢 | OR4 |
| 2 重送結帳 | 租約、固定結果；換內容回 `409 IDEMPOTENCY_KEY_CONFLICT` | OR4 |
| 3、4 變價、缺貨、部分缺貨 | 檢查順序；預留全有或全無 | OR4 |
| 5 金流逾時 | `ordering` 照常逾時，之後的成功由裁決處理 | OR5＋模組六 |
| 6 通知重複或亂序 | Inbox、`payment_decisions` | OR5 |
| 7 晚到付款 | 裁決表第 3 至 7 列，逾時跑過與沒跑各一次 | OR5 |
| 8 付款撞逾時 | 訂單列鎖；逾時先完成就重新保留 | OR5 |
| 9 處理中斷 | 狀態、歷程、裁決、指令同一交易 | OR5 |
| 10 取消撞出貨 | 訂單列鎖，100 輪 | OR6、OR7 |
| 11 退款失敗 | 訂單維持 `CANCELLING`，只有退款完成才推進 | OR6＋模組六 |
| 12 對帳 | 模組六；`payment_decisions` 提供我方裁決 | 模組六 |
| 13 付款兩次 | 裁決表第 1 列 | OR5 |
| A 付款後秒取消 | 庫存單向收斂。取消中收到付款事件時走裁決第 0 或第 1 列，待付款直接取消後才付款走第 2 列 | OR6 |
| B 背景停擺 | 反查的六種結果與例外 | OR8 |
| C 恢復途中當機 | 單一交易，重送同一事件 | OR5 |
| R1 換卡成功 | 付款失敗不發事件，不影響訂單 | OR5＋模組六 |
| R2 不延長期限 | 期限不可變更；`findCheckoutForPayment` 回 `DEADLINE_PASSED` | OR3、OR5 |

**不變量**

| 不變量 | 檢查方式 |
| ----- | ----- |
| I1、I2、I3 | 庫存的兩句核對，加上「有訂單就有對應的預留」 |
| I4 | 每個 `checkout_id` 最多一筆 `SETTLED`；每筆 `REFUND` 恰好一筆退款指令 |
| I5 | 裁決金額合計等於有效訂單加退款指令的金額 |
| I6、I10 | 歷程版本連續、前後相接、最後一筆等於訂單狀態；沒有表外的轉換 |
| I7 | 收斂後沒有 `PENDING`、`FAILED` 事件；全部重送一次，資料不變 |
| I8 | 每個請求最多一張訂單 |
| I9 | 總額等於明細合計，且是 100 的倍數 |

**其他重點**

| 重點 | 要驗證的事 |
| ----- | ----- |
| 中斷點 | [4.3](#43-每個中斷點的結果) 的六個位置，各測 30 秒前後、2 分鐘前後 |
| 舊執行者 | 停在預留前、預留後、建單前、補償前，另一個請求接手後再放行 |
| 提交結果不明 | 在提交前與提交後中斷連線，分別驗證 |
| 等待 | 連線池設為 2，20 個同鍵請求等待時，其他買家仍能結帳 |
| 限流 | 20 個同鍵首次請求不可出現 `429`；Redis 拒絕連線、無回應、延遲 200 毫秒 |
| 同付款兩個事件 | 第一個缺貨退款、補貨、第二個到達：維持退款 |
| 退款完成 | 多付那筆先退完，訂單仍是 `CANCELLING` |
| 轉換表 | 81 種狀態組合；API 表每一格；拒絕紀錄在主交易回滾後仍存在 |
| 出貨重送 | 單號相同、單號不同、物流商不同 |
| 確認收貨與自動完成 | 同時發生只有一筆歷程；7 天前後 1 毫秒 |
| 遮罩 | 一、二、三、四個漢字，英文單名與全名，擴充區漢字、表情符號 |
| 個資 | [10.3](#103-個資) 的搜尋 |
| 契約 | 四份 JSON Schema 兩邊驗證；從登入、結帳到購物車扣減的完整流程 |

## 十七、差異與已定事項

### 17.1 與其他文件的差異

| 位置 | 差異 | 處理 |
| ----- | ----- | ----- |
| PRD `ORD-FR-001` | 可送 `expectedPriceVersion` | 只收 `expectedPriceMinor`，PRD 已更正 |
| PRD `ORD-FR-003`、`009` | 詳情可用對外單號查詢 | 單號只用於清單的完全比對，PRD 已更正 |
| PRD `ORD-FR-005` | 首次收到就鎖定 `settled_payment_id`；恢復分兩段 | 裁決成立才寫入，恢復用單一交易。PRD 與 ADR-0005 已補註 |
| PRD `ORD-FR-006` | 待付款取消的原因可選；`CANCELLED` 再取消回 `409` | 原因一律必填；要求轉到目前狀態視為重複，回 `200`。PRD 已更正 |
| PRD `ORD-FR-006`、付款 PRD | 以訂單事件通知退款 | 改走 `mercato.payment.commands.v1`，兩份都已更正 |
| PRD `ORD-FR-009` | 使用不存在的權限點 | 改為程式現有的名稱 |
| PRD `ORD-FR-010` | 事件欄位 `buyerId` | 改為 `customerId` |
| PRD 7.2 | 列出 `shipments` 表 | 物流資料放在 `orders`，見 [2.2](#22-欄位約束與索引) |
| `mercato.md` 第十一節、測試計畫 K8 | 中斷後沒有預留就重新檢查 | 已建立工作階段且未滿 2 分鐘時沿用保存的價格，與「檢查通過後不受變動影響」一致。兩處已更正 |
| `mercato.md` 第六節、測試計畫 | 結帳同鍵不同內容使用另一組狀態碼與代碼 | 統一為 `409 IDEMPOTENCY_KEY_CONFLICT` |
| `cart.md` 3.3 | 設定名稱 `mercato.cart.*` | 改為共用名稱，見[第十一節](#十一共用的數量上限) |

### 17.2 待決定事項

沒有。原本的四題已於 2027-01-02 決定，結果見 [17.3](#173-已定事項)。

### 17.3 已定事項

* 同鍵不同內容回 `409`，結帳與調帳使用同一個代碼（owner 已決定）。
* P0 只收台灣手機；取消原因一律必填。
* 以下四項於 2027-01-02 決定，前兩項由產品與 owner，後兩項由 owner：
  * **P0 後台不能取消待付款的訂單**，15 分鐘後會自動釋放。
  * **P0 不支援修改物流單號**。P1 新增「更正單號」操作，保留更正前的值並寫審計。
  * **P0 不刪除收件資訊**。正式上線前由 owner 訂出保存期限；刪除時一併處理 `checkout_requests.content_hash`，因為它是由姓名、手機、地址算出來的。
  * **P0 不留查看完整收件資訊的紀錄**。P1 有客服角色時再加入。
* 訂單事件 P0 只有 `mercato.order.created`；退款走獨立指令 topic。

## 十八、交接重點

**後端**
* 先寫 [4.3](#43-每個中斷點的結果) 與 [4.4](#44-接手與補償) 的失敗測試，再寫結帳。最容易寫錯的是：忘了核對 `lease_token`、把 `release` 放到另一個交易、缺貨時漏掉 `release`。
* V2 直接採用 [2.3](#23-v2-migration-草案)，再產生 jOOQ 程式碼。業務 SQL 不可出現 `NOW()`。
* 寫拒絕紀錄與 `DENIED` 審計之前，主交易必須已結束。
* 庫存 B3：`reserve` 的件數上限請預留改讀共用設定。

**Alex**
* 進入結帳確認頁時產生一把鍵。結果不明、`CHECKOUT_IN_PROGRESS`、`429`、`503` 用同一把鍵與同一份內容重試；內容改變，或收到變價、缺貨、不可購買並確認後，換新的鍵。
* 成功後以 `checkoutId` 發起付款，倒數以 `paymentDeadlineAt` 為準。201 不代表目前狀態，重新整理時請查詳情。
* 取消一律要填原因，並提醒不要填個人資料。取消成功後顯示「退款處理中」，直到 `CANCELLED`。
* 後台清單直接顯示後端遮罩後的文字。出貨前請員工再次確認單號，送出後不能改。

**Mary**
* 測試矩陣依[第十五節](#十五需求追溯)與[第十六節](#十六測試重點)。K8 以更新後的條件為準；重複取消預期是 `200`。
* 最重要的三條：有訂單就有庫存；每筆付款只有一個結果；失去租約的執行者不能改變任何資料。

**Dennis**
* 依[第十二節](#十二觀測)建立告警。值班手冊增加：付款事件失敗如何查明後重送、取消遲未完成時找誰處理。
* 確認各實例有校時。孤兒掃描依[第十四節](#十四後端-pr-切法)的三個條件才開啟。
* Redis 故障時結帳照常進行，但沒有限流，要能從告警得知。

**模組六（付款）必須提供**
1. 先上線 `mercato.payment.request_refund` 的消費者，再開始發付款成功事件。
2. 以 `paymentId` 保證最多一筆全額退款，重送指令不重複退款。
3. [7.4](#74-付款事件已確認) 兩個事件，與付款或退款狀態同一交易寫出，`partitionKey` 為 `checkoutId`。
4. `firstConfirmedAt` 只寫一次，同一筆付款重複通知時不變。
5. 發起付款前呼叫 `findCheckoutForPayment`，只在 `PAYABLE` 時扣款，金額以它為準。不要依賴 `ordering` 的其他內容。
6. 人工結案也要發退款完成事件，否則訂單會一直停在 `CANCELLING`。
7. 不訂閱 `mercato.order.events.v1`。
