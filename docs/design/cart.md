# 購物車（Cart）系統分析與設計

> **依據**：[購物車 PRD & SRS](../cart/prd-srs.md)（以下簡稱 PRD）、[`mercato.md`](../mercato.md)、[測試計畫](../p0a-test-plan.md) C1–C11、K19、K20；權限與錯誤格式沿用 [IAM 設計](iam.md)，鎖與逾時沿用[庫存設計](inventory.md)。需求內容不在此重抄，只寫怎麼做。
> **架構取捨**：[ADR-0015](../adr/ADR-0015-cart-without-holds-event-deduction-and-non-idempotent-add.md)（不鎖價不預留、事件扣減、加入不做冪等）、[ADR-0012](../adr/ADR-0012-jooq-data-access.md)（jOOQ）、[ADR-0001](../adr/ADR-0001-naming-schema-per-module-and-boundary-enforcement.md)（模組邊界）。
> **標示**：〔已實作〕是 main（`3c6a14e`）上已有的行為，其餘都是本次設計、尚未寫程式。「實測」指 2027-01-02 在拋棄式 PostgreSQL 18.7 容器執行過 SQL，不代表 Java 已完成。

## 一、範圍與元件

### 1.1 範圍

PRD 的 P0：已登入買家的購物車查詢、加入、改數量、移除、清空，以及下單後扣減。不含 OpenAPI（後端下一步產出）、前台畫面、訪客購物車、賣家分組與折扣運費。

### 1.2 元件與相依

```mermaid
flowchart LR
    BUYER["已登入買家"]
    subgraph CORE["mercato-core"]
        ORD["ordering<br/>結帳、訂單"]
        OB["outbox-core<br/>Outbox、Inbox"]
        subgraph CART["cart"]
            WEB["購物車 API"]
            SVC["購物車服務<br/>鎖、上限、警示、金額"]
            CON["訂單事件消費者"]
        end
        CAT["catalog"]
        INV["inventory"]
        IAM["iam"]
    end
    DB[("mercato_cart")]
    BUYER --> WEB
    WEB --> SVC
    WEB -- "iam.api：買家身分、權限點" --> IAM
    SVC -- "catalog.api：批次查價格與狀態" --> CAT
    SVC -- "inventory.api：批次查庫存" --> INV
    SVC --> DB
    ORD -- "同交易寫訂單事件" --> OB
    OB -. "mercato.order.created" .-> CON
    CON -- "Inbox 去重" --> OB
    CON --> SVC
```

實線是編譯期相依的方向（使用者與資料庫除外），虛線是事件投遞。

* **沒有循環**：`cart` 新增對 `iam`、`catalog`、`inventory` 的相依，這三個模組都不依賴 `cart`。`arch-tests` 的 `noCyclesBetweenDomainModules` 會持續把關。
* **`cart` 與 `ordering` 互不依賴程式**，只共用事件契約。`cart` 在自己的 `internal` 定義事件名稱與只含所需欄位的 record。
* **`cart.api` 沒有對外方法**：沒有其他模組需要同步呼叫購物車，所以 `CartModuleApi` 維持空的邊界標記，扣減邏輯 `deductItems` 放在 `internal`。

### 1.3 必守規則

1. **`503` 或 `409` 就代表這次沒有寫入。** `POST` 是累加而且沒有冪等鍵；若寫入後才回 `503`，買家重試就會多加一次。做法見 [4.1](#41-加入購物車)，例外情況見[第六節](#六交易鎖與逾時)。
2. **不預留庫存、不鎖價格**，也不自動刪除品項或調整數量。
3. **不對買家揭露庫存數量**，只給警示。與公開可售查詢、結帳缺貨清單一致。
4. **依賴故障不可當成缺貨或下架**：查詢失敗一律回 `503`。

## 二、資料模型

### 2.1 ER 圖

```mermaid
erDiagram
    carts ||--o{ cart_items : "包含"
    carts {
        varchar cart_id PK
        varchar buyer_id UK "Token 的 sub"
        timestamptz created_at
        timestamptz updated_at
    }
    cart_items {
        varchar cart_id PK, FK
        varchar sku_id PK "來自 catalog，只存值"
        integer quantity
        bigint added_price_minor "基準價"
        varchar added_currency
        bigint added_price_version
        timestamptz created_at "排序依據"
        timestamptz updated_at
    }
```

沒有跨 schema 的外鍵。另外使用既有的 `mercato_outbox.processed_events`，只透過 `InboxGuard` 存取。

### 2.2 欄位、約束與索引

| 項目 | 規則 |
| ----- | ----- |
| `carts.cart_id` | `crt_` 加上 UUIDv7。買家已有唯一的 `buyer_id`，仍保留獨立主鍵，是因為 P1 的訪客購物車沒有買家 |
| `carts.buyer_id` | 已驗證 Token 的 `sub`，也就是 `iam` 的 `account_id`，長度同為 128。`uq_carts_buyer` 保證一位買家一台 |
| `cart_items` 主鍵 | `(cart_id, sku_id)`，同一個 SKU 只會有一列 |
| `quantity`、`added_price_minor` | 各有 `> 0` 的 CHECK |
| `added_price_version` | `>= 1` 的 CHECK |
| `added_currency` | 三個大寫字母的 CHECK，與 `Money` 的規則相同；P0 只會是 `TWD` |
| `created_at` | 這個 SKU 首次加入的時間，決定顯示順序。移除後重新加入視為新的品項 |
| 外鍵 `fk_cart_items_cart` | `ON DELETE CASCADE`。P0 不刪除 `carts`；P1 清除訪客購物車時使用 |

* **種類與件數上限不寫成資料庫約束**：它們是可調整的設定，調低後還要保留超標的舊資料。
* **不另外建排序索引**：主鍵的前綴 `cart_id` 已能找到整台車，最多約 50 列，記憶體排序即可（見[實測](#24-實測結果)）。
* 時間欄位都沒有預設值，一律由應用層的 `Clock` 傳入。

### 2.3 V2 migration 草案

檔名 `V2__create_cart_tables.sql`。`V1` 只建立了 schema，不修改。目前沒有任何購物車資料，不需回填，也不需停機。

```sql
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
```

### 2.4 實測結果

2027-01-02，`postgres:18.7-alpine` 拋棄式容器，依序執行 V1、V2 與下列情境，結束後已清除容器。併發情境都用兩個以上的獨立連線。

| 項目 | 結果 |
| ----- | ----- |
| 約束 | 重複買家、重複 SKU 被 `23505` 拒絕；數量 0、價格 0、版本 0、幣別 `twd` 被 `23514` 拒絕；沒有時間 `23502`；不存在的購物車 `23503` |
| 同時首次建車，先到的提交 | 後到的在 `INSERT ... ON CONFLICT DO NOTHING` 等待，之後插入 0 列，再鎖到同一台車。只有一台車，數量 2＋3＝5 |
| 同時首次建車，先到的回滾 | 後到的改由自己建車，正常完成。沒有唯一鍵錯誤 |
| 49 種時同時加入第 50 種 | 先到的成功；後到的取得鎖後看到 50 種，拒絕並回滾。最後恰好 50 種 |
| 等鎖逾時（已有購物車） | `55P03: canceling statement due to lock timeout`，3 秒後失敗，沒有寫入 |
| 等鎖逾時（首次建車） | 等待唯一鍵時也適用 `lock_timeout`，同樣是 `55P03`，沒有寫入 |
| 寫入後同一交易內的查詢逾時 | `statement_timeout` 中止，整筆回滾，數量維持原值；連線的設定也恢復 |
| 40 個連線各加入 25 次同一個 SKU | 1,000 筆全部成功，數量恰好 1,000，一台車 |
| 較舊的價格版本較晚寫入 | 現有版本 5，以版本 4 加入：數量增加，基準價不變；以版本 6 加入：基準價更新 |
| 同一事件併發投遞兩次、再重送一次 | 第二筆等第一筆結束後插入 0 列，三次只扣一次：5−2＝3 |
| 扣減與加入同時進行 | 加入等扣減結束，5−2＋3＝6 |
| 扣減後回滾再重送 | 回滾時 Inbox 紀錄一併消失，重送正常扣減；扣的數量大於車內數量時刪除該列 |
| 查詢計畫（20,000 台車、100 萬個品項） | 走 `uq_carts_buyer` 與 `pk_cart_items`，50 列記憶體排序，共約 0.5 毫秒（本機容器） |

## 三、業務規則

### 3.1 警示

每個品項各自回報 `warnings`，順序固定如下。排序只為了讓畫面與測試穩定，不代表嚴重程度。

1. `ITEM_UNAVAILABLE`：查不到 SKU，或 `SkuOffer.available()` 為 `false`（商品未上架或 SKU 停售）。
2. `PRICE_CHANGED`：目前的金額或幣別與基準價不同。**不比較版本**，價格改了又改回來時不警示。
3. `OUT_OF_STOCK`：可售為 0，或沒有庫存列。
4. `INSUFFICIENT_STOCK`：可售大於 0 但少於車內數量。與 `OUT_OF_STOCK` 互斥。

完整組合只有以下 13 種：

| # | 商品狀態 | 價格 | 庫存 | `warnings` | 計入總金額 |
| :-----: | ----- | ----- | ----- | ----- | :-----: |
| 1 | 可購買 | 相同 | 足夠 | `[]` | ✓ |
| 2 | 可購買 | 相同 | 不足 | `[INSUFFICIENT_STOCK]` | ✓ |
| 3 | 可購買 | 相同 | 0 | `[OUT_OF_STOCK]` | |
| 4 | 可購買 | 不同 | 足夠 | `[PRICE_CHANGED]` | ✓ |
| 5 | 可購買 | 不同 | 不足 | `[PRICE_CHANGED, INSUFFICIENT_STOCK]` | ✓ |
| 6 | 可購買 | 不同 | 0 | `[PRICE_CHANGED, OUT_OF_STOCK]` | |
| 7 | 下架或停售 | 相同 | 足夠 | `[ITEM_UNAVAILABLE]` | |
| 8 | 下架或停售 | 相同 | 不足 | `[ITEM_UNAVAILABLE, INSUFFICIENT_STOCK]` | |
| 9 | 下架或停售 | 相同 | 0 | `[ITEM_UNAVAILABLE, OUT_OF_STOCK]` | |
| 10 | 下架或停售 | 不同 | 足夠 | `[ITEM_UNAVAILABLE, PRICE_CHANGED]` | |
| 11 | 下架或停售 | 不同 | 不足 | `[ITEM_UNAVAILABLE, PRICE_CHANGED, INSUFFICIENT_STOCK]` | |
| 12 | 下架或停售 | 不同 | 0 | `[ITEM_UNAVAILABLE, PRICE_CHANGED, OUT_OF_STOCK]` | |
| 13 | **查不到 SKU** | 不比較 | 不比較 | `[ITEM_UNAVAILABLE]` | |

* 第 13 種的商品名稱、規格、目前價格與小計都是 `null`，即使庫存有紀錄也不再加其他警示。基準價與數量照常回傳。
* 第 7 至 12 種查得到資料，名稱、目前價格與小計照常回傳。
* 警示是查詢當下的結果，只供顯示。能否成交由結帳重新檢查。

### 3.2 金額與總計

| 欄位 | 計算方式 |
| ----- | ----- |
| `items[].subtotalMinor` | 目前單價 × 數量；查不到 SKU 為 `null` |
| `totalAmountMinor` | 只加總第 3.1 節「計入總金額」打勾的品項。庫存不足的以車內數量計入 |
| `currency` | P0 固定 `TWD` |
| `totalQuantity` | **全部**品項的數量總和，含無法購買的 |
| `distinctSkuCount` | **全部**品項的種類數 |

**溢位**：`catalog` 的單價上限是 10,000,000,000 分，資料庫有 CHECK。設定值限制在種類 1–100、件數 1–999，超出範圍就啟動失敗。因此總金額最多 999,000,000,000,000，遠低於 `long`，也低於 JavaScript 能精確表示的整數上限（約 9,007 兆）。

程式仍用 `Math.multiplyExact`、`Math.addExact`。萬一因資料被手動改壞而溢位，該小計與 `totalAmountMinor` 回 `null` 並寫 `ERROR` 日誌；不回 `500`，也不回一個假的最大值。這樣買家仍能查看並移除品項。

### 3.3 上限

兩個設定各管各的：

| 設定 | 預設 | 只限制 |
| ----- | :-----: | ----- |
| `mercato.purchase-limits.max-distinct-skus` | 50 | 加入**新的** SKU |
| `mercato.purchase-limits.max-qty-per-sku` | 99 | **該** SKU 的數量 |

設定由購物車、結帳與庫存共用，歸屬見[訂單設計第十一節](ordering.md#十一共用的數量上限)。

種類數已超標時（上限調低過），車內已有的 SKU 仍可在件數上限內增加。以下 `M` 是件數上限、`K` 是種類上限、`q` 是請求數量、`cur` 是車內原數量。

**`POST` 加入**

| 情況 | 結果 |
| ----- | ----- |
| `q` 小於 1、不是 JSON 整數、大於 `M` | `400 INVALID_REQUEST` |
| SKU 已在車內，`cur + q ≤ M` | `200`，不論種類數是否超標 |
| SKU 已在車內，`cur + q > M`（含 `cur` 已超標） | `409 CART_LIMIT_EXCEEDED`（`QTY_PER_SKU`） |
| SKU 不在車內，種類數 `< K` | `200` |
| SKU 不在車內，種類數 `≥ K` | `409 CART_LIMIT_EXCEEDED`（`DISTINCT_SKUS`） |

兩種超限不會同時發生：已在車內只看件數；不在車內時 `q ≤ M` 已檢查過，只看種類。

**`PUT` 改數量**，由上而下取第一個符合的：

| 情況 | 結果 |
| ----- | ----- |
| `q` 小於 1、不是 JSON 整數 | `400 INVALID_REQUEST` |
| 沒有購物車，或 SKU 不在車內（不論 `q` 多大） | `404 NOT_FOUND` |
| `q ≤ cur`（調低或維持） | `200`，即使仍大於 `M` |
| `q > cur`，`q ≤ M` | `200`，不論種類數是否超標 |
| `q > cur`，`q > M`，`cur ≤ M` | `400 INVALID_REQUEST` |
| `q > cur`，`q > M`，`cur > M`（上限調低過） | `409 CART_LIMIT_EXCEEDED`（`QTY_PER_SKU`） |

* `PUT` 不檢查商品是否可購買：已下架的品項也能改數量，回應會帶警示。
* 移除、清空與下單扣減不受任何上限影響。

**與其他文件的核對**

| 來源 | 結果 |
| ----- | ----- |
| PRD `CART-FR-005` | 一致。PRD 把「種類已超標時能否增加既有品項」交給本文件，定為可以 |
| `mercato.md` 第十一節第 6 項 | 原文「調低上限後……不能再增加」與「單次輸入超過上限回 `400`」沒有分清楚兩種上限與 `PUT`，本 PR 已改寫 |
| 測試計畫 C7 | 「不能再增加」請依上表解讀：超標的那個上限才擋 |
| PR #23 | 兩處不同：種類超標時連既有品項也不能增加；`PUT` 大於 `M` 一律回 `400`，所以從 60 調到 40（新上限 20）會被拒絕，違反 PRD |

### 3.4 基準價

* 只有 `POST` 會更新基準價；`PUT`、查詢與扣減都不動。
* 基準價含金額、幣別與 `priceVersion`，三個一起更新。
* **只往前走**：只在查到的版本不小於現有版本時才更新。兩個裝置同時加入時，較早查到舊價格的那筆可能較晚寫入，沒有這個條件就會把基準價蓋回舊價。更新寫在同一句 SQL，已[實測](#24-實測結果)。

### 3.5 品項順序

`created_at` 由新到舊，再依 `sku_id`。再次加入同一個 SKU、改數量、扣減後仍有剩餘，都不改變位置。

## 四、流程

### 4.1 加入購物車

```mermaid
sequenceDiagram
    participant B as 買家
    participant C as cart
    participant X as catalog、inventory
    participant D as mercato_cart
    B->>C: POST /api/v1/cart/items（skuId、quantity）
    C->>C: 檢查格式與單次數量，不符回 400
    rect rgb(235, 245, 255)
        Note over C,X: 取得鎖之前，唯讀
        C->>D: 讀出車內的 SKU
        C->>X: 批次查車內 SKU 加上要加入的 SKU
        alt 查詢失敗
            C-->>B: 503，沒有寫入
        else 要加入的 SKU 不可購買
            C-->>B: 409 ITEM_UNAVAILABLE，沒有寫入
        end
    end
    rect rgb(240, 250, 240)
        Note over C,D: 短交易
        C->>D: BEGIN，設定逾時
        C->>D: 沒有購物車就新增，再鎖定購物車列
        alt 等鎖超過 3 秒
            C-->>B: 503，已回滾
        end
        C->>D: 讀出全部品項
        opt 有剛才沒查到的 SKU，或查到的價格比基準價舊
            C->>X: 只補查這幾個（同一交易）
            alt 補查失敗
                C-->>B: 503，已回滾
            end
        end
        C->>C: 檢查上限
        alt 超過上限
            C-->>B: 409 CART_LIMIT_EXCEEDED，已回滾
        end
        C->>D: 新增或累加，基準價只往前走
        C->>D: 讀回全部品項
        C->>C: 用已查到的資料組出回應
        C->>D: COMMIT
    end
    C-->>B: 200，完整購物車
```

* **回應在提交前就組好**，提交後只剩輸出 JSON。提交後不再查任何資料，所以不會出現「已寫入卻回 `503`」。
* 先查 `catalog`，不可購買就直接拒絕，不必再查庫存。
* 首次加入被拒絕時整筆回滾，不會留下空的購物車列。

**鎖內補查**

正常情況不會發生。只有在讀出 SKU 之後、取得鎖之前，同一位買家的另一個裝置剛好加了新品項，或以更新的價格加入時才需要。

* 補查放在寫入之前。結果取代舊的那幾筆，寫入與回應用同一份資料。
* 補查後發現要加入的 SKU 已不可購買，回滾並回 `409 ITEM_UNAVAILABLE`。
* **單體內可接受**：補查是同一個資料庫、同一條連線上的一般讀取，不取得列鎖、不經網路，也不多佔連線；每句最多 5 秒；期間只擋住同一位買家自己的寫入。
* **P2 拆服務時必須改**：屆時補查會變成持鎖呼叫網路。改為先放開鎖、重新查詢、重跑整個流程，最多 2 次，仍不一致就回 `503`。

### 4.2 改數量

```mermaid
sequenceDiagram
    participant B as 買家
    participant C as cart
    participant X as catalog、inventory
    participant D as mercato_cart
    B->>C: PUT /api/v1/cart/items/{skuId}（quantity）
    C->>C: 檢查格式，不符回 400
    C->>D: 讀出車內的 SKU
    alt 沒有購物車或 SKU 不在車內
        C-->>B: 404 NOT_FOUND
    end
    C->>X: 批次查車內全部 SKU，失敗回 503
    C->>D: BEGIN，鎖定購物車列（不建車）
    C->>D: 讀出全部品項
    alt SKU 已被其他裝置移除
        C-->>B: 404 NOT_FOUND，已回滾
    else 調高且超過上限
        C-->>B: 400 或 409，已回滾
    else 可以修改
        C->>X: 需要時補查，失敗回 503 並回滾
        C->>D: 更新數量，不動基準價
        C->>D: 讀回品項，組出回應，COMMIT
        C-->>B: 200，完整購物車
    end
```

結果是最後提交的為準。重送同一個 `PUT` 結果不變。

### 4.3 查詢

```mermaid
sequenceDiagram
    participant B as 買家
    participant C as cart
    participant D as mercato_cart
    participant X as catalog、inventory
    B->>C: GET /api/v1/cart
    C->>D: 唯讀交易，以 buyer_id 讀出品項（不加鎖、不建車）
    alt 沒有購物車或沒有品項
        C-->>B: 200，空購物車，不查其他模組
    else 有品項
        C->>X: 一次 findSkus、一次 findStocks
        alt 任一失敗
            C-->>B: 503，不可當成缺貨或下架
        else 成功
            C-->>B: 200，警示與總計
        end
    end
```

一定要**先讀購物車，再查商品**。順序相反時，可能拿較舊的價格去比對較新的基準價，出現錯誤的變價警示。

### 4.4 移除與清空

```mermaid
sequenceDiagram
    participant B as 買家
    participant C as cart
    participant D as mercato_cart
    B->>C: DELETE /api/v1/cart/items/{skuId} 或 DELETE /api/v1/cart
    C->>D: BEGIN，鎖定購物車列（不建車）
    alt 有購物車
        C->>D: 刪除該品項或全部品項
    end
    C->>D: COMMIT
    C-->>B: 204，沒有內容
```

* 原本就沒有購物車或品項，一樣回 `204`。
* 完全不查 `catalog` 與 `inventory`，所以這兩個模組故障時買家仍能清理購物車。
* 前端用現有資料移除畫面上的那一列，再重新 `GET` 更新總金額。

### 4.5 下單扣減

```mermaid
sequenceDiagram
    participant O as ordering
    participant R as Outbox Relay
    participant C as cart 消費者
    participant I as Inbox
    participant D as mercato_cart
    participant P as 買家另一裝置
    O->>O: 建立訂單，同交易寫 mercato.order.created
    R->>C: 投遞（每個消費者一個交易）
    C->>C: 不是建單事件就略過；檢查版本與內容
    C->>D: 設定等鎖與單句逾時
    C->>I: 新增（cart, eventId）
    alt 已處理過（重複投遞）
        I-->>C: 0 列，不再扣減
    else 第一次
        C->>D: 鎖定購物車列
        Note over P,D: 同時的加入在此排隊
        alt 沒有購物車
            C->>C: 不建立，視為完成
        else 有購物車
            C->>D: 每個 SKU 扣除購買數量，扣到 0 以下就刪除該列
        end
    end
    C->>D: COMMIT（Inbox 與購物車一起）
    P->>D: 取得鎖，以扣減後的數量累加
```

* 車內沒有該 SKU 就略過；不在訂單內的品項、多加的數量與基準價都不動。
* 只看數量，不分辨是哪一次加入。扣減前移除又重新加入，仍會被扣（`mercato.md` 已定案）。
* **訂單逾時或取消後不放回購物車**：買家可能已改買別的，自動放回會造成意外的數量。`cart` 對其他訂單事件一律略過。
* 扣減在下單後非同步執行，正常約一秒內完成。這段時間查購物車仍會看到已購買的品項。

## 五、模組契約與事件

### 5.1 `catalog.api`〔已實作，不需改動〕

`List<SkuOffer> findSkus(Collection<String> skuIds)`：一次查詢，含各種狀態的商品，查不到的不列出。用到 `productId`、`productTitle`、`available()`，以及 `sku` 的 `specName`、`attributes`、`imageUrl`、`priceMinor`、`currency`、`priceVersion`。

### 5.2 `inventory.api`：新增 `findStocks`

目前只有單筆的 `findStock`，以及只回是否有貨的 `findInStockSkuIds`。逐筆呼叫會變成 50 次查詢，因此新增：

```java
/**
 * Stock levels in SKU ID order; SKUs without stock records are left out and count as zero. Takes no locks, so the
 * answer is for display only. Never decide a sale on it; only {@code reserve} can do that.
 */
List<StockLevel> findStocks(Collection<String> skuIds);
```

* **兩邊共用**：購物車與模組三的後台批次查詢（[庫存 B4](inventory.md#132-後端-pr-切法)）都需要。**由先做的 PR 新增，後做的直接使用**，不可各寫一個。
* B4 的回應需要 `updatedAt`，所以新增時一併在 `StockLevel` 加上 `updatedAt`，避免之後再改一次 record。
* 沒有庫存列的 SKU 不列出：購物車視為 0；B4 補成 0／0、`updatedAt` 為 `null`。查詢失敗要丟例外，不可回空清單。
* 空集合直接回空清單。數量上限由呼叫端控制。以 jOOQ 實作，寫法同 `findInStockSkuIds`（單一陣列參數）。
* 數量只在 `cart` 內部用來算警示，不寫進回應、日誌或指標。

### 5.3 訂單建立事件

`cart` 訂閱 `mercato.order.events.v1`，只處理 `mercato.order.created`、`schemaVersion` 1，consumer group 為 `cart`。只讀以下欄位，其餘忽略：

| 欄位 | 用途與檢查 |
| ----- | ----- |
| `eventId` | Inbox 去重 |
| `data.customerId` | 對應 `carts.buyer_id`；非空，最長 128 |
| `data.items[].skuId` | 符合 `[A-Za-z0-9_-]{1,64}` |
| `data.items[].quantity` | 整數，至少 1。不套用購物車上限 |

**買家識別不一致**：查核結果是**目前的契約沒有保證兩者相同**。

| 來源 | 寫法 |
| ----- | ----- |
| 購物車的 `buyer_id` | Token 的 `sub`，即 `AuthenticatedActor.subjectId()` 與 `iam` 的 `account_id`（[ADR-0008](../adr/ADR-0008-identity-and-authorization-boundary.md)） |
| `mercato.md` 第七節的範例 | `customerId: "cus_0193fa1122"`，看起來是另一種編號；程式中沒有任何地方產生 `cus_` 編號 |
| [訂單 PRD](../ordering/prd-srs.md) `ORD-FR-010` | 原寫成 `buyerId`，已更正為 `customerId` |

**修正**：欄位名稱維持 `customerId`，**值就是 Token 的 `sub`**，不另設顧客編號。本 PR 已把 `mercato.md` 的範例與說明改清楚；訂單 PRD 已由模組五設計更正。若兩者不同，`cart` 會找不到購物車而什麼都不扣，也不會報錯，所以必須有跨模組測試。

### 5.4 消費失敗與影響範圍

沿用現有 Outbox 做法，與庫存指令、搜尋索引相同。

| 情況 | 處理 |
| ----- | ----- |
| 其他訂單事件 | 略過，算處理成功 |
| 內容無法解析、版本不支援、欄位缺漏或不合格式、`items` 為空 | `NonRetryableEventException`，直接轉 `FAILED` 並告警 |
| 等鎖逾時、資料庫錯誤 | 一般例外，自動重試 5 次，間隔 1、2、4、8、16 秒；仍失敗轉 `FAILED` |
| 沒有購物車、車內沒有該 SKU | 正常完成，不是錯誤 |

`FAILED` 之後由 `SUPER_ADMIN` 以既有的 `POST /api/v1/admin/outbox/{eventId}/replay` 重送。購物車的變更已回滾，重送仍只扣一次。

**同一分區被擋住時影響誰**。分區是 `topic` 加上 `checkoutId`：

| 對象 | 影響 |
| ----- | ----- |
| 這筆訂單、庫存預留 | 不受影響。訂單已提交；庫存指令走獨立的 topic |
| 其他結帳，含同一位買家的 | 不受影響 |
| 這位買家 | 已購買的品項留在購物車，可能誤以為還沒買 |
| 同一筆結帳的 `payment` | 不受影響。退款走獨立的 `mercato.payment.commands.v1`，`payment` 不訂閱訂單事件（[ADR-0016](../adr/ADR-0016-checkout-lease-and-single-payment-decision.md)） |

### 5.5 模組五必須提供

1. 建立訂單的**同一交易**寫出 `mercato.order.created`，topic 為 `mercato.order.events.v1`，`partitionKey` 為 `checkoutId`。
2. `data.customerId` 的值是下單買家 Token 的 `sub`。欄位名稱統一為 `customerId`，不用 `buyerId`。
3. `data.items[]` 每筆都有 `skuId` 與 `quantity`，不可為空，**同一個 SKU 只出現一次**。數量是這張訂單實際購買的數量。
4. 每張訂單只寫一次建立事件，`idempotencyKey` 為 `{orderId}:v1:created`。補送一律用 Outbox 重送原事件；用新的 `eventId` 再寫一筆，Inbox 無法辨識，會重複扣減。
5. 契約檔放在 `mercato-core/contracts/json-schema/`，兩個模組的測試都要驗證它，並有一個測試從真實登入、結帳一路驗到購物車被扣減。
6. 開始寫訂單事件之前，`cart` 的消費者必須已上線。沒有訂閱者的事件會重試後轉 `FAILED`。
7. **退款不要和購物車扣減排在同一個分區。** 已定案：退款走獨立的 `mercato.payment.commands.v1`，見[訂單設計 7.3](ordering.md#73-退款指令)。

結帳的品項以請求為準，`ordering` 不讀取購物車。

## 六、交易、鎖與逾時

* **鎖順序**：HTTP 寫入只鎖一列 `carts`。事件扣減先寫 Inbox，再鎖 `carts`。沒有人持有 `carts` 之後再等 Inbox，所以不會死鎖。
* 品項列不另外加鎖，所有寫入都先取得 `carts` 的鎖。新增購物車與鎖定必須是兩句 SQL：第二句才看得到別人剛提交的列。
* **與庫存及結帳不互相等待**：`cart` 對 `mercato_catalog`、`mercato_inventory` 只有一般讀取，不取得列鎖，PostgreSQL 的讀取也不會被它們的列鎖擋住；`ordering` 不碰 `mercato_cart`。
* 交易隔離為預設的 `READ COMMITTED`。等待後的每句 SQL 都要看到最新提交的資料。

| 逾時 | 數值 | 範圍 |
| ----- | ----- | ----- |
| 等鎖 | `SET LOCAL lock_timeout = '3s'` | 每次寫入，含等待其他人建車與等待 Inbox |
| 單句 SQL | `SET LOCAL statement_timeout = '5s'` | 寫入交易，以及鎖外與 `GET` 的唯讀查詢 |
| 整筆交易 | 10 秒 | 同[庫存 5.3](inventory.md#53-交易鎖與逾時) |

事件消費者要在呼叫 `InboxGuard` **之前**設定逾時，否則同一事件被兩個 Relay 同時投遞時，後到的會無限等待第一個。

鎖外查詢與 `GET` 各用一個唯讀交易，依序讀購物車、`catalog`、`inventory`，共用一條連線，並保證逾時設定生效。

**哪些結果可以相信「沒有寫入」**

| 買家看到的 | 是否寫入 | 前端該怎麼做 |
| ----- | ----- | ----- |
| `400`、`401`、`403`、`404`、`409` | 沒有 | 依錯誤提示處理 |
| `503`，內容有 `code: SERVICE_UNAVAILABLE` | 沒有 | 可以直接重送 |
| `500`、連線中斷、逾時、沒有 `code` 的 `502`／`503`／`504` | **不確定** | **先重新 `GET`**，比對數量後再決定；不可直接重送 `POST` |

實作要點：只有在**開始提交之前**發生的錯誤才能對應成 `503`。提交當下連線中斷，資料庫可能已經提交，這時要回 `500 INTERNAL_ERROR`，不可回 `503`。

## 七、API

前綴 `/api/v1/cart`。五支端點都需要權限點 `cart:own:manage`，都是 `Cache-Control: no-store`。OpenAPI 由後端下一步產出到 `docs/api/cart-openapi.yaml`，以下是邊界。

| 方法與路徑 | 請求 | 成功 | 其他狀態碼 |
| ----- | ----- | ----- | ----- |
| `GET /api/v1/cart` | – | `200`，完整購物車 | 503 |
| `POST /api/v1/cart/items` | `skuId`、`quantity` | `200`，完整購物車 | 400、409、503 |
| `PUT /api/v1/cart/items/{skuId}` | `quantity` | `200`，完整購物車 | 400、404、409、503 |
| `DELETE /api/v1/cart/items/{skuId}` | – | `204`，沒有內容 | 400、503 |
| `DELETE /api/v1/cart` | – | `204`，沒有內容 | 503 |

五支都可能回 401、403、500。`DELETE` 的 503 只來自自己的資料庫或授權查詢。

**請求**

* `skuId`：`[A-Za-z0-9_-]{1,64}`。
* `quantity`：必填，JSON 整數。`1.0`、`1e0`、`"1"`、`true`、`null` 與超出 `int` 的數值都回 `400`。
* 不接受 `buyerId`、`cartId` 或價格；多出的欄位忽略，不影響結果。

**回應**

```json
{
  "items": [
    {
      "skuId": "sku_00981",
      "productId": "prd_00120",
      "productTitle": "無線耳機",
      "specName": "黑",
      "attributes": [{ "name": "顏色", "value": "黑" }],
      "imageUrl": null,
      "quantity": 3,
      "addedPriceMinor": 100000,
      "addedCurrency": "TWD",
      "currentPriceMinor": 120000,
      "currentCurrency": "TWD",
      "subtotalMinor": 360000,
      "warnings": ["PRICE_CHANGED", "INSUFFICIENT_STOCK"]
    }
  ],
  "distinctSkuCount": 1,
  "totalQuantity": 3,
  "totalAmountMinor": 360000,
  "currency": "TWD",
  "limits": { "maxDistinctSkus": 50, "maxQtyPerSku": 99 }
}
```

* 查不到 SKU 時，`productId`、`productTitle`、`specName`、`attributes`、`imageUrl`、`currentPriceMinor`、`currentCurrency`、`subtotalMinor` 都是 `null`。欄位一律出現，不省略。
* `imageUrl` 是規格自己的圖，可能沒有。`catalog.api` 的 `SkuOffer` 目前不含商品主圖。
* `limits` 是目前的設定值，供畫面提示上限與停用加號，前端不必寫死 99。
* 沒有 `availableQty`，也不回 `cartId`、`buyerId` 與價格版本：前端用不到。結帳的 `expectedPriceMinor` 就用 `currentPriceMinor`。

**空購物車**，從未建車與已清空相同：

```json
{
  "items": [],
  "distinctSkuCount": 0,
  "totalQuantity": 0,
  "totalAmountMinor": 0,
  "currency": "TWD",
  "limits": { "maxDistinctSkus": 50, "maxQtyPerSku": 99 }
}
```

## 八、錯誤碼

格式照 `mercato.md` 第六節，**不新增代碼**。多個錯誤同時成立時，依 `401 → 403 → 400 → 404 → 409` 回第一個。`503` 與 `500` 不排順序，在哪一步故障就在哪一步回應。

| 狀態與 `code` | 觸發條件 | `details` |
| ----- | ----- | ----- |
| `401 UNAUTHENTICATED` | 沒登入或 Token 無效 | – |
| `403 FORBIDDEN` | 員工 Token，或沒有權限點 | – |
| `403 ACCOUNT_NOT_ACTIVE` | 買家帳號不是 `ACTIVE` | – |
| `400 INVALID_REQUEST` | `skuId` 或 `quantity` 不合規則；單次數量超過上限（見 [3.3](#33-上限)） | 單次數量超過上限時，`POST` 與 `PUT` 固定回 `errors` 一筆：`field: quantity`、`code: LIMIT_EXCEEDED`。其他格式錯誤不用這個 code |
| `404 NOT_FOUND` | `PUT` 的 SKU 不在本人車內 | – |
| `409 ITEM_UNAVAILABLE` | 加入不可購買或不存在的 SKU | `items: [{ skuId }]` |
| `409 CART_LIMIT_EXCEEDED` | 超過種類或件數上限 | 見下方 |
| `503 SERVICE_UNAVAILABLE` | `catalog` 或 `inventory` 查詢失敗、等鎖或查詢逾時、資料庫或授權查詢故障 | – |
| `500 INTERNAL_ERROR` | 未預期的錯誤，或提交時連線中斷 | – |

* `POST` 同時不可購買又超過上限時，先回 `ITEM_UNAVAILABLE`。
* **`PUT` 的例外**：「超過件數上限」要先知道車內原數量才能判斷，所以排在 `404` 之後。格式錯誤的 `400` 仍在最前面。
* 對買家不區分是哪個模組故障，只寫在日誌與指標。

`CART_LIMIT_EXCEEDED` 的 `details`：

| 欄位 | 種類超限 | 件數超限 |
| ----- | ----- | ----- |
| `limitType` | `DISTINCT_SKUS` | `QTY_PER_SKU` |
| `limit` | 目前的種類上限 | 目前的件數上限 |
| `current` | 車內種類數 | 該 SKU 車內原數量 |
| `skuId` | 要加入的 SKU | 該 SKU |

`cart` 用自己的例外處理器，做法與 `catalog` 後台相同（`@Order(HIGHEST_PRECEDENCE)`、`CorrelationId.current()`），不讓 `iam` 認識購物車的錯誤。呼叫 `catalog.api`、`inventory.api` 丟出的例外要在 `cart` 包成自己的例外；否則 `IllegalArgumentException` 會被共用處理器當成買家輸入錯誤，回成 `400`。

## 九、權限與審計

* 權限點 `cart:own:manage`〔已實作〕已指派給 `BUYER`，不需要新的 migration。端點以 `@PreAuthorize("hasAuthority('cart:own:manage')")` 檢查。
* `/api/v1/**` 已限定買家 realm，員工 Token 在進入購物車之前就回 `403`。
* 買家 ID 只取自 `ActorContext.requirePermission(...)` 回傳的 `subjectId()`。路徑、查詢參數與內容都沒有買家或購物車編號，因此沒有可以竄改的對象。
* `ACCOUNT_NOT_ACTIVE` 需要 `mercato.security.authorization-source=database` 才會出現（[IAM 第八節](iam.md)）；預設的 `token` 模式下，停權最慢在 Access Token 到期後生效。
* **不寫審計**：這是買家對自己資料的日常操作，不涉及他人或後台。追查用日誌與 Trace。

## 十、觀測

買家、購物車、SKU、商品、訂單編號都不可當標籤。計數器在啟動時先以 0 註冊；成功類的計數在交易提交後才遞增。

| 指標 | 標籤 | 說明 |
| ----- | ----- | ----- |
| `http_server_requests_seconds`〔已有〕 | `uri`（路徑樣板）、`method`、`status` | 延遲與 5xx，不另做一份。目前沒有開啟直方圖，要先開啟才能算 p95 |
| `mercato_cart_rejections_total` | `reason`：`item_unavailable`、`distinct_skus`、`qty_per_sku` | 被拒絕的寫入 |
| `mercato_cart_dependency_failures_total` | `dependency`：`catalog`、`inventory`；`operation`：`view`、`add`、`update` | 因依賴失敗而回 `503` |
| `mercato_cart_lock_timeouts_total` | `operation`：`add`、`update`、`remove`、`clear`、`deduct` | 等鎖逾時 |
| `mercato_cart_late_lookups_total` | 無 | 鎖內補查次數，應該很少 |
| `mercato_cart_deductions_total` | `result`：`deducted`、`nothing_to_deduct` | 已完成的扣減，重複投遞不計 |
| `mercato_cart_deduction_failures_total` | `reason`：`invalid_event`、`error` | 每次失敗的嘗試。訂單 topic 有多個消費者，只看 Outbox 指標分不出是誰失敗 |
| `mercato_outbox_failed_total{topic}`〔已有〕 | `topic="mercato.order.events.v1"` | 訂單事件轉 `FAILED` |

`nothing_to_deduct` 長期佔大多數，代表買家識別可能對不上（見 [5.3](#53-訂單建立事件)）。

| 告警 | 試跑條件 |
| ----- | ----- |
| 扣減失敗 | 訂單 topic 的 `FAILED` 5 分鐘內增加 ≥ 1，且 `mercato_cart_deduction_failures_total` 同時增加 |
| 依賴故障 | 依賴失敗 5 分鐘內增加 ≥ 10 |
| 5xx 比率 | 購物車端點 5 分鐘內 5xx 超過 1%，且請求數 ≥ 100 |
| 等鎖逾時 | 5 分鐘內增加 ≥ 5 |
| 延遲 | p95 超過 200 毫秒，持續 10 分鐘 |
| 拒絕尖峰 | 任一 `reason` 5 分鐘內增加 ≥ 100；只通知，不值班 |

都是試跑值，依實際流量校準。日誌與 Trace 沿用 `correlationId` 與 `traceparent`；事件扣減使用信封中的值。

## 十一、後續階段

**P1 訪客購物車與登入合併**

* `carts` 增加訪客識別（只存雜湊），`buyer_id` 改為可空，並以 CHECK 要求恰好一個。現有資料不需搬移。
* 合併時依固定順序鎖兩台車，逐項套用與 `POST` 相同的累加、上限與基準價規則。合併後超過上限怎麼處理，由產品在 P1 決定。
* 合併後刪除訪客購物車，並清除過期的訪客購物車。

**P2 多賣家與拆服務**

* 賣家分組：由 `catalog` 查回 `sellerId` 放進品項，資料表不必存。多張訂單各有自己的事件與 `eventId`，扣減不需改。
* 拆服務：[4.1](#41-加入購物車) 的鎖內補查必須改寫；兩個批次查詢改為遠端呼叫，要有自己的逾時與熔斷。
* 事件改走 Kafka 後，每個消費者各自前進，`cart` 失敗不再擋住其他消費者。

## 十二、PR #23 盤點

以 [PR #23](https://github.com/joe830507/mercato-platform/pull/23) 的 `861472d`（基準 `bfb6def`）對照 main 的 `3c6a14e`，中間相差 69 個提交。

### 12.1 與 main 是否相容

| 檢查 | 結果 |
| ----- | ----- |
| `git merge-tree --write-tree` | 沒有文字衝突 |
| 合併結果的正式程式 | 可以編譯 |
| `CartModuleIntegrationTest` | **編譯失敗**：`SkuSnapshot` 建構子已改，`CatalogModuleApi`、`InventoryModuleApi` 的替身缺少新方法 |
| `CartIntegrationTest` | **編譯失敗**，共 16 行：`changePrice`、`changeStatus`、`changeSkuStatus` 多了 `expectedVersion`，`NewProduct`、`NewSku` 的欄位已改 |

也就是說 GitHub 顯示可合併，但合併後 CI 一定失敗。

### 12.2 與本設計的差異

| # | PR #23 的行為 | 影響 |
| :-----: | ----- | ----- |
| 1 | 組回應時每個 SKU 呼叫一次 `findStock` | 50 種就是 50 次查詢，而且在持鎖期間，違反 `CART-NFR-001`、`002` |
| 2 | 持鎖期間查 `catalog`；依賴失敗回 `500` | 沒有 `503`，也分不清是否寫入 |
| 3 | 沒有等鎖與單句逾時 | 最長等到連線逾時 60 秒 |
| 4 | `PUT` 大於上限一律 `400`；種類超標時既有品項不能增加 | 見 [3.3](#33-上限) |
| 5 | 基準價無條件覆蓋 | 較舊的價格可能蓋掉較新的 |
| 6 | 回應含 `availableQty`、`buyerId`、`cartId`，以及與 `warnings` 重複的四個布林值 | 揭露庫存數量；缺貨時 `insufficientStock` 也是 `true` |
| 7 | 查不到 SKU 時以基準價當目前價格，並照算庫存警示；無法購買的也計入總金額 | 顯示錯誤的價格與總額 |
| 8 | 扣減在 `cart.api`，由呼叫端決定交易，沒有事件消費者 | 與事件扣減的決定不同 |
| 9 | `DELETE` 回 `200` 與購物車 | 依賴故障時無法移除 |
| 10 | 全部使用 `JdbcClient`；由舊到新排序 | 改 jOOQ、改為新到舊 |

### 12.3 逐檔處置

| 檔案（行數） | 現況 | 處置 |
| ----- | ----- | ----- |
| `V2__create_cart_tables.sql`（31） | 欄位與約束與本設計相同 | **修改後沿用**：移除排序索引、加幣別 CHECK、唯一鍵改名 |
| `StrictIntegerDeserializer`（22） | 只收 JSON 整數，可直接編譯 | **直接沿用** |
| `CartConfiguration`（9） | 註冊設定 | **直接沿用** |
| `CartItemWarning`（13） | 四種警示 | **直接沿用**，移到 `internal` 並調整順序 |
| `CartProperties`（36） | 兩個上限與檢查 | 修改後沿用：改用 PRD 的名稱、加範圍 |
| `application.yml`（3） | 兩個設定 | 修改後沿用：同上 |
| `pom.xml`（42） | 相依 | 修改後沿用：加 jOOQ、Outbox、觀測函式庫 |
| `CartService`（423） | 建車加鎖、累加、扣減、格式檢查正確；組回應、上限與 `PUT` 不符 | 修改後沿用，約三分之一可留 |
| `CartRepository`（231） | SQL 正確，但要改 jOOQ 並合併語句 | 修改後沿用，主要留語意 |
| `CartController`（90） | 路徑與輸入檢查正確 | 修改後沿用：改用權限點、`204`、`no-store` |
| `CartExceptionHandler`（96） | 格式正確 | 修改後沿用：改用 `CorrelationId`、加 `503`、改 `details` |
| `CartLimitExceededException`（44）、`CartItemUnavailableException`（22）、`CartDeductionLine`（14） | 可用 | 修改後沿用，移到 `internal` |
| `CartView`（32）、`CartItemView`（41） | 欄位與本設計不同 | **不用**，依[第七節](#七api)重寫 |
| `CartModuleApi`（41） | 六個公開方法 | **不用**，維持空的邊界標記 |
| `CartModuleInternal`（刪除 9 行） | 刪除骨架 | 直接沿用 |
| `CartModuleIntegrationTest`（489，9 個測試） | 併發、上限、扣減、回滾 | 修改後沿用：改替身；`cartAboveLoweredSkuLimitCannotGrowButCanShrink` 的預期與本設計相反，要改 |
| `CartIntegrationTest`（658，10 個測試） | 權限、CRUD、隔離、輸入、價差與警示、HTTP 併發 | 修改後沿用：改 `catalog` 的呼叫、`204`、回應欄位；金額溢位測試不用，因為單價已有上限 |

### 12.4 建議

**從最新 main 重新開分支，取用 PR #23 的 migration、檢查邏輯與測試；新 PR 合併後由 owner 關閉 #23、保留分支。** 證據支持這個做法：

* 沒有文字衝突，所以 rebase 不難，但也沒有好處：服務、資料存取、回應與兩份測試都要改。
* 差異集中在持鎖範圍、依賴失敗與交易邊界，正是這個模組最重要的部分。在舊結構上修補，比依[第四節](#四流程)重寫流程更容易漏掉。
* 有兩處不可照抄：**上限檢查**（第 4 點）與**組回應**（第 1、6、7 點）。

**可沿用比例（估計）**：以新增的 2,337 行計算，正式程式與設定 1,190 行約可留 45%，測試 1,147 行約可留三分之二，合計約 **55%**。完全不必改的只有約 2%。測試情境的價值最高，19 個測試中有 17 個的意圖可以保留。

取檔方式：`git checkout origin/feat/p0a-cart -- <路徑>`，並在提交說明註明來源 PR。

## 十三、後端 PR 切法

編號用 `CT`，避免與測試案例 C1–C11 混淆。

| 順序 | PR | 內容 | 前置 |
| :-----: | ----- | ----- | ----- |
| CT1 | OpenAPI | `docs/api/cart-openapi.yaml`，依[第七節](#七api)、[第八節](#八錯誤碼) | 本文件 |
| CT2 | `inventory.api` 批次查詢 | [5.2](#52-inventoryapi新增-findstocks) 的 `findStocks` 與測試。庫存 B4 若已新增就省略 | 庫存 B3 合併後，避免同時改同一個介面 |
| CT3 | 購物車本體 | V2、jOOQ 產生碼、服務、五支 API、錯誤處理、拒絕與依賴指標 | CT1、CT2 |
| CT4 | 訂單事件扣減 | 消費者、Inbox、扣減指標；以符合契約的測試事件驗證 | CT3；事件契約與模組五確認 |
| CT5 | 告警與壓測 | 直方圖、Grafana 規則、滿載 50 種的延遲 | CT3、CT4 |

CT3 不可再拆成「先有寫入、之後才做 503」：那段期間的重試會多加數量。CT4 必須在 `ordering` 開始寫訂單事件之前上線。

## 十四、需求追溯

| 需求 | 設計位置 | PR |
| ----- | ----- | :-----: |
| `CART-FR-001` 查詢與多警示 | [3.1](#31-警示)、[3.2](#32-金額與總計)、[4.3](#43-查詢) | CT3 |
| `CART-FR-002` 加入與累加 | [3.4](#34-基準價)、[4.1](#41-加入購物車) | CT3 |
| `CART-FR-003` 改數量 | [3.3](#33-上限)、[4.2](#42-改數量) | CT3 |
| `CART-FR-004` 移除與清空 | [4.4](#44-移除與清空) | CT3 |
| `CART-FR-005` 上限與調低相容 | [3.3](#33-上限) | CT3 |
| `CART-FR-006` 下單扣減 | [4.5](#45-下單扣減)、[5.3](#53-訂單建立事件) 至 [5.5](#55-模組五必須提供) | CT4 |
| `CART-FR-007` 多裝置併發 | [2.4](#24-實測結果)、[第六節](#六交易鎖與逾時) | CT3、CT4 |
| `CART-FR-008` 隔離與錯誤契約 | [第八節](#八錯誤碼)、[第九節](#九權限與審計) | CT1、CT3 |
| `CART-NFR-001` 併發安全與短交易 | [4.1](#41-加入購物車)、[第六節](#六交易鎖與逾時) | CT3 |
| `CART-NFR-002` 批次查詢與 `503` | [4.3](#43-查詢)、[5.1](#51-catalogapi已實作不需改動)、[5.2](#52-inventoryapi新增-findstocks) | CT2、CT3、CT5 |
| `CART-NFR-003` 一致性與模組邊界 | [1.2](#12-元件與相依)、[第二節](#二資料模型)、[3.2](#32-金額與總計) | CT3 |
| `CART-NFR-004` 觀測 | [第十節](#十觀測) | CT3 至 CT5 |
| `CART-NFR-005` 擴充預留 | [第十一節](#十一後續階段) | – |

## 十五、測試重點

整合測試使用 Testcontainers 的真實 PostgreSQL。併發案例判斷最後結果，不限定哪一方勝出。

| 重點 | 要驗證的事 |
| ----- | ----- |
| 失敗不寫入 | `catalog`、`inventory` 各自失敗，發生在鎖外與鎖內補查；等鎖逾時。都回 `503`，資料庫與之前完全相同，依賴恢復後重送只加一次 |
| 提交結果不明 | 提交時中斷連線，回 `500` 而不是 `503` |
| 鎖內補查 | 用 barrier 讓另一個裝置在等鎖期間加入新品項、以新價格加入同一品項；回應含全部品項，沒有錯誤的變價警示 |
| 查詢次數 | 50 種時 `findSkus`、`findStocks` 各一次；`DELETE` 與空購物車都是 0 次 |
| 警示 | [3.1](#31-警示) 的 13 種組合逐一驗證內容、順序與總金額；改價後改回；兩種下架（商品、單一規格） |
| 上限 | [3.3](#33-上限) 每一格；調低設定後的每一格；第 50 種與第 99 件的併發 |
| 基準價 | 較舊版本較晚寫入；`PUT` 後警示仍在；再次加入後消失 |
| 併發 | 首次加入 20 個請求；50 次同 SKU；加入、改數量、移除、清空、扣減兩兩交錯（C5） |
| 扣減 | K19 的五種情況；同一事件投遞三次與兩個 Relay 同時投遞；沒有購物車；扣減中途失敗後重送；其他訂單事件略過；各種壞內容直接 `FAILED` |
| 隔離 | 兩位買家操作同一 SKU；內容塞入 `buyerId` 無效；員工 Token、停權買家 |
| 輸入 | `1.5`、`1.0`、`"1"`、`true`、`null`、超出 `int`；非法 `skuId`；都不寫 `ERROR` 日誌 |
| 不預留 | 所有購物車操作前後，庫存與流水完全相同；任何回應都找不到可售數量 |
| 契約 | 事件符合共用的 JSON Schema；`customerId` 等於 Token 的 `sub` |

## 十六、差異與已定事項

### 16.1 與其他文件的差異

| 位置 | 差異 | 處理 |
| ----- | ----- | ----- |
| PRD `CART-FR-001` | 可售數量只用來算警示，不回給買家 | PRD 1.4 已補註 |
| PRD `CART-FR-004` | 兩個 `DELETE` 定為 `204` | PRD 已更正 |
| PRD `CART-FR-006` | 原本列出公開介面與事件兩種做法，定為只走事件 | PRD 已更正 |
| PRD 5.3 循序圖 | 原圖在提交後才查商品與庫存，失敗時會變成「已寫入卻回 `503`」；另外圖中的分號讓 mermaid 無法顯示 | PRD 已更正 |
| PRD 7.2 | OpenAPI 路徑改為 `docs/api/cart-openapi.yaml`，與其他模組一致 | PRD 已更正 |
| `mercato.md` 第七節 | `customerId` 範例像是另一種編號 | 已改為 Token 的 `sub` |
| `mercato.md` 第十一節第 6 項 | 沒有清空 API；兩種上限與 `PUT` 沒有分清楚 | 已改寫 |
| 測試計畫 T2 | 「不在車內的規格改數量或移除、已下架商品改數量」沒有規定 | 依序為 `404`、`204`、允許並帶警示 |
| 訂單 PRD `ORD-FR-010` | 事件欄位寫 `buyerId` | 已由模組五設計改為 `customerId` |

### 16.2 待決定事項

都不影響 CT1 至 CT3 開工。

| # | 問題 | 建議 | 由誰決定 |
| :-----: | ----- | ----- | ----- |
| Q1 | 購物車扣減失敗會擋住同一筆結帳後續的訂單事件 | **已定案**：退款走 `mercato.payment.commands.v1`，`payment` 不訂閱訂單事件（[ADR-0016](../adr/ADR-0016-checkout-lease-and-single-payment-decision.md)） | 已由架構決定 |
| Q2 | `SkuOffer` 沒有商品主圖，規格沒有自己的圖時，購物車只能顯示預設圖 | P0 接受；P1 做前台時在 `SkuOffer` 增加商品主圖，購物車沿用 `imageUrl` 欄位 | 產品 |
| Q3 | 本文件在回應增加 PRD 沒有列出的 `limits` | 採用，否則前端要寫死可調整的數值 | 產品 |

## 十七、交接重點

**後端**
* 先寫 [4.1](#41-加入購物車) 的失敗測試，再寫流程。回應要在提交前組好；提交階段的錯誤不可回 `503`。
* V2 直接採用 [2.3](#23-v2-migration-草案)。取用 PR #23 時，不要照抄上限檢查與組回應的程式。
* `findStocks` 與庫存 B4 共用，動工前先確認對方是否已新增。

**Alex**
* 依 `warnings` 顯示，不要自己重算。同一品項最多三種警示並存；畫面不可出現「剩 N 件」。
* 加入購物車的按鈕送出後要停用。結果不明時先重新 `GET`，不可自動重送，見[第六節](#六交易鎖與逾時)的表。
* 查不到 SKU 的品項沒有名稱與價格，要有固定文字與移除按鈕。規格圖可能是空的。
* 無法購買或缺貨的品項不在總金額內，要讓買家看得出來。剛下單後購物車可能還沒更新，不要假設會立刻清空。

**Mary**
* 測試矩陣依[第十四節](#十四需求追溯)與[第十五節](#十五測試重點)。C7 的「不能再增加」與 T2 以本文件為準。
* 最重要的一條：每個 `503` 與 `409` 之後，資料庫必須與請求前完全相同。

**Dennis**
* 依[第十節](#十觀測)建立告警。值班手冊增加：扣減失敗如何查原因與重送，不需檢查退款，它走另一個 topic。
* `http_server_requests_seconds` 要開啟直方圖才有 p95，會影響全站的指標量，先在 P0b 評估。

**模組五（訂單）**
* [5.5](#55-模組五必須提供) 的七點是 CT4 與結帳上線的前提，做法已定於[訂單設計第七節](ordering.md#七契約)。
