# 庫存管理（Inventory）系統分析與設計

> **依據**：[庫存 PRD & SRS](../inventory/prd-srs.md)（以下簡稱 PRD）、[`mercato.md`](../mercato.md)；權限、審計與錯誤格式沿用 [IAM 設計](iam.md)，後台 API 的寫法沿用[商品目錄設計](catalog-search.md)。需求內容不在此重抄，只寫怎麼做。
> **架構取捨**：[ADR-0003](../adr/ADR-0003-postgresql-conditional-update-for-inventory.md)（防超賣與上限）、[ADR-0005](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md)（狀態與仲裁）、[ADR-0014](../adr/ADR-0014-append-only-stock-ledger-as-adjustment-idempotency-record.md)（流水帳）。
> **標示**：〔已實作〕是 main（`0ad2b73`）上已有的行為；〔新增〕、〔修改〕是本次設計、尚未寫程式。「實測」指 2026-12-31 在拋棄式 PostgreSQL 18.7 容器執行過 SQL，不代表 Java 已完成。

## 一、範圍與元件

### 1.1 範圍

PRD 的 P0：單倉庫存、預留與狀態轉換、不可修改的流水帳、後台調帳與查詢、監控與孤兒掃描。不含 OpenAPI（後端下一步產出）、後台畫面、多倉與賣家自助。

### 1.2 元件與相依

```mermaid
flowchart LR
    BUYER["買家、訪客"]
    OPS["平台營運"]
    subgraph CORE["mercato-core"]
        ORD["ordering<br/>訂單、付款期限仲裁"]
        SEA["search"]
        subgraph INV["inventory"]
            PUB["公開可售查詢"]
            ADM["後台查詢、調帳"]
            SVC["預留與狀態轉換"]
            CON["指令消費者"]
            JOB["孤兒掃描、核對、積壓指標"]
        end
        CAT["catalog<br/>SKU 與賣家"]
        IAM["iam<br/>授權、審計"]
        OB["outbox-core"]
    end
    DB[("mercato_inventory")]
    BUYER --> PUB
    OPS --> ADM
    ORD -- "inventory.api：reserve、reacquire" --> SVC
    ORD -- "同交易寫指令" --> OB
    OB -. "commit、release、cancel_restock" .-> CON
    ORD -- "實作 CheckoutOrderLookup" --> JOB
    SEA -- "inventory.api：批次可售" --> SVC
    ADM -- "catalog.api：確認 SKU、取得賣家" --> CAT
    ADM -- "iam.api：權限、審計" --> IAM
    ADM --> SVC
    CON --> SVC
    JOB --> SVC
    SVC --> DB
```

實線是編譯期相依的方向（使用者與資料庫除外），虛線是事件投遞。

* **沒有循環**：`catalog` 目前只依賴 `iam` 與共用函式庫，不依賴 `inventory`，所以新增 `inventory` → `catalog`、`inventory` → `iam` 不會形成環。`search` 已依賴兩者，也不受影響。
* **`inventory` 不依賴 `ordering`**：反查訂單的介面定義在 `inventory.api`，由 `ordering` 實作，箭頭方向仍是 `ordering` → `inventory`。`iam` 的 `AccountDeactivationCheck` 是同樣的做法（[IAM 7.4](iam.md#74-iamapi-契約)）。
* `arch-tests` 的 `noCyclesBetweenDomainModules` 會持續把關。

### 1.3 名稱對照

本文件只用左欄。

| 名稱 | PRD 用語 | 意思 |
| ----- | ----- | ----- |
| `HELD` | `RESERVED` | 已預留，等待付款 |
| `COMMITTED` | 相同 | 已付款，庫存已售出 |
| `RELEASED` | 相同 | 未付款，預留已退回 |
| `CANCELLED_RESTOCKED` | `RESTOCKED` | 已取消，終態 |
| 流水 `ADJUST` | `MANUAL_ADJUST` | 人工調帳 |
| 流水 `CANCEL_RESTOCK` | `RESTOCK` | 取消回補 |
| `reacquire` | ADR-0005 的 `ReReserveAndCommit` | 寬限期內重新扣回庫存 |

## 二、資料模型

### 2.1 ER 圖

```mermaid
erDiagram
    stock ||--o{ reservation_line : "被預留"
    stock ||--o{ stock_movement : "每次變動一筆"
    reservation ||--o{ reservation_line : "包含"
    stock {
        varchar sku_id PK
        varchar seller_id
        integer available_qty
        integer reserved_qty
        timestamptz created_at
        timestamptz updated_at
    }
    reservation {
        varchar checkout_id PK
        varchar status
        timestamptz payment_deadline_at "新增"
        timestamptz created_at
        timestamptz updated_at
    }
    reservation_line {
        varchar checkout_id PK, FK
        varchar sku_id PK, FK
        varchar seller_id
        integer quantity
    }
    stock_movement {
        bigint movement_id PK
        varchar sku_id FK
        varchar seller_id
        varchar movement_type
        varchar checkout_id "與 adjustment_id 二擇一"
        varchar adjustment_id UK "調帳冪等鍵"
        integer available_delta
        integer reserved_delta
        integer available_before "新增"
        integer available_after "新增"
        integer reserved_before "新增"
        integer reserved_after "新增"
        varchar reason "放寬到 500"
        varchar actor_id "新增"
        varchar correlation_id "新增"
        timestamptz occurred_at
    }
```

沒有跨 schema 的外鍵。`sku_id`、`seller_id` 來自 `catalog`，`checkout_id` 來自 `ordering`，都只存值。

### 2.2 欄位、約束與索引

`stock`、`reservation`、`reservation_line` 與 `stock_movement` 都已存在（[V2](../../mercato-core/modules/inventory/src/main/resources/db/migration/inventory/V2__create_stock_and_reservations.sql)），下表只列規則與異動。

| 資料表 | 規則 | 狀態 |
| ----- | ----- | ----- |
| `stock` | 每個 SKU 一列；兩個數量各有 `>= 0` 的 CHECK | 已實作 |
| | `chk_stock_total`：兩數量相加不超過 10,000,000，加總前轉 `BIGINT` | 新增 |
| `reservation` | 每個 `checkout_id` 一列；沒有明細的列是「空紀錄」，見 [3.2](#32-轉換表) | 已實作 |
| | `payment_deadline_at`：`HELD` 時必填（`chk_reservation_deadline`），空紀錄為空 | 新增 |
| | `idx_reservation_held_deadline (payment_deadline_at, checkout_id) WHERE status = 'HELD'`，供積壓指標與孤兒掃描 | 新增 |
| `reservation_line` | `seller_id` 放在明細，因為 P2 一次結帳可能跨賣家；`quantity > 0` | 已實作 |
| `stock_movement` | `uq_stock_movement_checkout (checkout_id, sku_id, movement_type)`：同一筆結帳對同一個 SKU 的每種轉換最多一次 | 已實作 |
| | `uq_stock_movement_adjustment (adjustment_id)`：調帳冪等鍵 | 已實作 |
| | `idx_stock_movement_sku (sku_id, movement_id)`：流水查詢與游標分頁直接使用，不需新索引 | 已實作 |
| | 前後數量 4 欄必填，`chk_stock_movement_balance` 保證「前＋增減＝後」 | 新增 |
| | `actor_id` 必填：調帳是員工帳號 ID，其他一律 `SYSTEM` | 新增 |
| | `correlation_id`：新資料由程式必填，歷史資料為空 | 新增 |
| | `reason` 由 256 放寬到 500 字元；`chk_stock_movement_reason` 要求調帳必填 | 修改 |
| | 兩個 trigger 禁止修改、刪除、清空 | 新增 |

* 單筆預留 1～99 件由程式檢查，不加資料庫 CHECK：`mercato.md` 把這個上限定為可調整的設定，改設定不該需要 migration。
* 時間欄位都沒有預設值，一律由應用層的 `Clock` 傳入。
* 已售出的數量不另存欄位，由 `COMMITTED` 的明細加總。

### 2.3 V3 migration 草案

檔名 `V3__harden_stock_ledger.sql`。順序不可調換：先回填，再加約束，最後才建 trigger，否則 trigger 會擋住自己的回填。

```sql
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
```

說明：

* **歷史資料的操作者**：V2 沒有記錄，調帳填 `UNKNOWN`，其餘填 `SYSTEM`，不假造。
* **歷史流水可能出現負的「前後數量」**：現行 `adjustStock` 先寫流水、後鎖庫存列，兩筆併發調帳的 `movement_id` 順序可能與實際生效順序相反。最後的加總仍然正確，因此不對前後數量加 `>= 0` 的 CHECK。[4.3](#43-人工調帳) 改為先鎖列後，新資料不會再發生。
* **自帶驗證**：第 5 步只要有一個 SKU 對不上就丟例外，整份 migration 回滾，資料庫停在 V2。

升級前後可手動執行的檢查：

```sql
-- 升級前：超過上限的 SKU 會讓 V3 失敗，要先調降。
SELECT sku_id, available_qty, reserved_qty
  FROM mercato_inventory.stock
 WHERE available_qty::BIGINT + reserved_qty > 10000000;

-- 升級後：兩個 trigger 都存在且啟用（tgenabled = 'O'）。
SELECT tgname, tgenabled
  FROM pg_trigger
 WHERE tgrelid = 'mercato_inventory.stock_movement'::regclass AND NOT tgisinternal;
```

升級後再執行[第十一節](#十一帳實核對)的兩句核對 SQL，都應該是 0 列。

**部署限制**：V3 之後，舊版程式寫流水會因缺少必填欄位而失敗。因此 V3 必須與新的寫入程式放在同一個 PR，並停機升級：停止所有舊實例，執行 V3，再啟動新版。退版也要先停機，且要另寫 migration 放寬約束，不可直接啟動舊版。

### 2.4 實測結果

2026-12-31，`postgres:18.7-alpine` 拋棄式容器，依序執行 V1、V2、測試資料、V3。

| 項目 | 結果 |
| ----- | ----- |
| 回填 | 3 個 SKU、8 筆流水的前後數量全部正確，含一組 `movement_id` 與生效順序相反的調帳（中間值 −3，最後與庫存相符） |
| 對不上帳 | 刻意改動一個 SKU 後執行 V3：`stock_movement does not add up to stock for 1 SKU(s)`，整份回滾，沒有留下新欄位 |
| `UPDATE`、`DELETE`、`TRUNCATE` 流水 | 都被拒：`mercato_inventory.stock_movement is append-only; ... is not permitted` |
| `TRUNCATE stock CASCADE` | 被拒，連帶清空也擋得住 |
| 把三種操作寫成一個 row trigger | `0A000: TRUNCATE FOR EACH ROW triggers are not supported`，所以必須分成兩個 |
| 資料表擁有者停用 trigger 後刪除 | **可以刪除**，證實 trigger 不防擁有者 |
| 總量 10,000,001，以及兩欄都是 `INTEGER` 最大值 | 都由 `chk_stock_total` 拒絕（`23514`），沒有溢位錯誤 |
| 條件更新的邊界 | 加到剛好 10,000,000 成功；再加 1 影響 0 列，不丟例外 |
| 現行條件更新加上極大的增量 | `22003: integer out of range`，也就是現在會變成 `500`，證實需要轉 `BIGINT` |
| `HELD` 沒有期限、前後數量不平衡、舊版 INSERT | 分別被 `23514`、`23514`、`23502` 拒絕 |
| `reason` | 500 個中文字可寫入，501 個被拒（`22001`） |
| 同鍵同內容併發 | 後到的等鎖後讀到原紀錄，回第一次的結果 |
| 同鍵、不同 SKU 併發 | 後到的等唯一鍵，之後插入 0 列、回滾，回 `409`；沒有留下空的庫存列 |
| 40 個連線同時用同一把鍵，分別調兩個 SKU | 1 筆生效、19 筆重送結果、20 筆 `409`，沒有其他錯誤 |
| 等鎖超過 3 秒 | `55P03: canceling statement due to lock timeout` |
| 30 萬筆流水、20 萬筆預留 | V3 全部步驟約 4.4 秒（本機容器，僅供估計停機時間） |
| 查詢計畫 | 孤兒掃描走 `idx_reservation_held_deadline`；流水分頁反向掃描 `idx_stock_movement_sku`，沒有排序步驟 |

## 三、預留狀態

### 3.1 狀態圖

```mermaid
stateDiagram-v2
    [*] --> HELD : reserve 成功
    HELD --> COMMITTED : commit、reacquire
    HELD --> RELEASED : release
    HELD --> CANCELLED_RESTOCKED : cancelRestock
    COMMITTED --> CANCELLED_RESTOCKED : cancelRestock
    RELEASED --> COMMITTED : reacquire（有貨）
    RELEASED --> CANCELLED_RESTOCKED : cancelRestock
    [*] --> RELEASED : release 先到（空紀錄）
    [*] --> CANCELLED_RESTOCKED : cancelRestock 先到（空紀錄）
    CANCELLED_RESTOCKED --> [*]
```

### 3.2 轉換表

每格依序是：結果、`available`／`reserved` 的變化、流水類型。`n` 是該明細的數量。

| 目前狀態 | `commit` | `release` | `cancelRestock` | `reacquire` |
| ----- | ----- | ----- | ----- | ----- |
| `HELD` | → `COMMITTED`<br/>0／−n，`COMMIT` | → `RELEASED`<br/>+n／−n，`RELEASE` | → `CANCELLED_RESTOCKED`<br/>+n／−n，`CANCEL_RESTOCK` | → `COMMITTED`<br/>0／−n，`COMMIT` |
| `COMMITTED` | `UNCHANGED` | `UNCHANGED` | → `CANCELLED_RESTOCKED`<br/>+n／0，`CANCEL_RESTOCK`；**可能超過上限** | `UNCHANGED` |
| `RELEASED` | `REJECTED` | `UNCHANGED` | → `CANCELLED_RESTOCKED`<br/>庫存不變，沒有流水 | 有貨 → `COMMITTED`<br/>−n／0，`REACQUIRE`；缺貨 `OUT_OF_STOCK`，狀態不變 |
| `CANCELLED_RESTOCKED` | `UNCHANGED` | `UNCHANGED` | `UNCHANGED` | `REJECTED` |
| 沒有紀錄 | `NOT_FOUND` | 建立 `RELEASED` 空紀錄 | 建立 `CANCELLED_RESTOCKED` 空紀錄 | `NOT_FOUND` |

`RELEASED` 若是空紀錄，`reacquire` 回 `NOT_FOUND`，因為沒有明細可扣。

* **`cancelRestock` 不限定從 `COMMITTED` 開始**：取消與付款確認是兩個事件，取消可能先到。若略過，之後的 `commit` 會把庫存扣走，這批庫存就不會再回補。
* **`RELEASED` 收到 `commit` 時拒絕**：庫存可能已賣給別人，不能默默扣回。訂單端的正確流程是先呼叫 `reacquire`。
* **`reacquire` 直接到 `COMMITTED`**，不回到 `HELD`：否則遲到的 `release` 會把已付款的庫存放掉。
* **空紀錄**：之後才到的 `reserve` 會得到 `CHECKOUT_CLOSED`，不會佔住庫存。

### 3.3 轉換的寫法〔修改〕

1. `SELECT status ... FOR UPDATE` 鎖住預留列並讀出狀態〔已實作〕。
2. 依轉換表決定目標狀態；依 `sku_id` 順序更新各庫存列，並寫流水〔已實作〕。
3. 以前置狀態更新預留：`UPDATE reservation SET status = :target WHERE checkout_id = :id AND status = :expected`。影響列數不是 1 就丟例外並回滾〔修改：現在只用 `checkout_id` 當條件〕。

第 1 步的鎖已保證只有一方勝出；第 3 步的條件是最後防線，將來若有人漏了加鎖，會直接失敗而不是重複加減。

### 3.4 數量限制

| 限制 | 誰檢查 | 不符合時 |
| ----- | ----- | ----- |
| 每個 SKU 1～99 件、SKU 不重複 | 有 HTTP 端點的 `ordering` 先檢查；`inventory.reserve` 再檢查一次當防線〔新增上限〕 | `ordering` 回 `400 INVALID_REQUEST`；`reserve` 丟 `IllegalArgumentException`，既有的共用例外處理器也會對應到 `400` |
| 一次結帳最多 50 種 SKU | `ordering`。[`mercato.md`](../mercato.md) 第十一節已定案（與購物車相同，可調整），不是待確認事項 | `400 INVALID_REQUEST` |
| 單次調帳 ±100,000 且不為 0 | 後台調帳 API | `400 INVALID_REQUEST` |
| 可售數量不可為負 | 條件更新，CHECK 為後盾 | `409 INSUFFICIENT_STOCK` |
| 單一 SKU 總量 10,000,000 | 條件更新，CHECK 為後盾 | 調帳回 `409 STOCK_LIMIT_EXCEEDED`；回補見下方 |

`ReservationLine` 也用來讀取資料庫的明細，所以 99 的上限要寫在 `reserve`，不能寫在這個 record 的建構子，否則調降上限後會讀不出舊預留。

**取消回補超過上限**：總量只算可售加預留。商品售出後，營運可能已把庫存補到接近上限，這時再取消已付款的訂單就會超過。

* 整筆指令回滾，不可略過，也不可只回補一部分。`cancelRestock` 回傳新的結果 `STOCK_LIMIT_EXCEEDED`，由消費者轉成 `NonRetryableEventException`。
* 事件直接轉 `FAILED` 並告警。指令以 `checkoutId` 分區，所以只擋住這一筆結帳的後續指令。
* 營運先用負向調帳騰出空間，再由 `SUPER_ADMIN` 以既有的 `POST /api/v1/admin/outbox/{eventId}/replay` 重送。`OPS_ADMIN` 可以調帳，但沒有重送權限。

## 四、流程

### 4.1 全有或全無的預留

```mermaid
sequenceDiagram
    participant O as ordering
    participant I as inventory
    participant D as PostgreSQL
    O->>O: 檢查數量 1–99、不重複、最多 50 種
    O->>I: reserve(checkoutId, 付款期限, 明細)
    I->>D: 新增 reservation（HELD、期限），已存在則不新增
    alt checkoutId 已存在
        I->>D: 鎖定 reservation，讀明細
        I-->>O: ALREADY_RESERVED、LINES_MISMATCH 或 CHECKOUT_CLOSED
    else 第一次
        loop 依 sku_id 排序的每個品項
            I->>D: 條件更新 stock（可售足夠才扣）
            alt 影響 1 列
                I->>D: 寫 reservation_line 與 RESERVE 流水
            else 影響 0 列
                I->>I: 記下這個 SKU，繼續檢查下一個
            end
        end
        alt 沒有缺貨
            I->>D: COMMIT
            I-->>O: RESERVED
        else 有任何缺貨
            I->>D: 全部回滾
            I-->>O: OUT_OF_STOCK，附全部缺貨 SKU
            O-->>O: 回 409 OUT_OF_STOCK，附 skuId 與需求數量
        end
    end
```

* 做法與 [PR #19](https://github.com/joe830507/mercato-platform/pull/19) 相同：缺貨後仍依同樣順序試完其餘品項，只為了列出完整清單，最後一起回滾。清單只反映這次嘗試的當下。
* **對買家只回 `skuId` 與需求數量，不回可售數量**。公開查詢 `GET /api/v1/inventory/availability` 目前也只回 `inStock`，已核對沒有揭露數量；兩邊一致。
* `inventory` 只回缺貨的 SKU，需求數量由 `ordering` 從自己的明細帶出，不必多傳一次。
* 沒有庫存列的 SKU 一樣算缺貨。
* 呼叫 `reserve` 時外層不可已有訂單交易（`mercato.md` 第六節）。
* 重送同一個 `checkoutId` 時，付款期限不參與比對，也不更新，保留第一次的值。

### 4.2 付款撞上逾時，以及寬限期恢復

逾時由 `ordering` 判定，`inventory` 不計時。

```mermaid
sequenceDiagram
    participant P as 金流通知
    participant T as ordering 逾時排程
    participant O as orders（狀態 CAS）
    participant B as Outbox
    participant I as inventory
    par 同時發生
        P->>O: PENDING_PAYMENT → PAID
    and
        T->>O: PENDING_PAYMENT → EXPIRED
    end
    alt 付款先成功
        O->>B: 同交易寫 commit_reservation
        B->>I: commit：HELD → COMMITTED
        Note over T: 逾時的 CAS 影響 0 列，不送 release
    else 逾時先成功
        O->>B: 同交易寫 release_reservation
        P->>O: 首次確認時間在期限後 30 分鐘內
        O->>I: reacquire(checkoutId)
        alt release 還沒到（仍是 HELD）
            I-->>O: 直接轉 COMMITTED
            B->>I: 遲到的 release：不動作
        else 已 RELEASED，庫存足夠
            I-->>O: 重新扣回，轉 COMMITTED
        else 已 RELEASED，已被買走
            I-->>O: OUT_OF_STOCK，狀態不變
            O->>O: 維持 EXPIRED，自動退款
        end
    end
```

首次確認超過期限 30 分鐘、或買家已取消，一律由 `ordering` 退款，不呼叫 `reacquire`。

### 4.3 人工調帳

```mermaid
sequenceDiagram
    participant A as 後台
    participant S as inventory 後台服務
    participant C as catalog.api
    participant D as PostgreSQL
    A->>S: POST adjustments（Idempotency-Key、delta、reason）
    S->>S: 檢查權限與格式，reason 去除前後空白
    S->>C: findSkus([skuId])，此時沒有任何庫存鎖
    alt SKU 不存在
        S-->>A: 404 NOT_FOUND
    end
    S->>D: BEGIN，設定 lock_timeout
    S->>D: 沒有庫存列就新增 0／0
    S->>D: 鎖定這一列 stock
    S->>D: 以 adjustment_id 查流水
    alt 已有紀錄，內容相同
        S-->>A: 200，由原紀錄組出第一次的結果
    else 已有紀錄，內容不同
        S-->>A: 409 IDEMPOTENCY_KEY_CONFLICT
    else 沒有紀錄
        S->>D: 條件更新 stock，取回異動後數量
        alt 影響 0 列
            S->>D: ROLLBACK，不留流水
            S-->>A: 409 INSUFFICIENT_STOCK 或 STOCK_LIMIT_EXCEEDED
        else 影響 1 列
            S->>D: 新增流水，鍵已存在則不新增
            alt 新增 1 列
                S->>D: 寫審計，COMMIT
                S-->>A: 200，本次結果
            else 新增 0 列（別的 SKU 同時用了同一把鍵）
                S->>D: ROLLBACK，再讀一次原紀錄
                S-->>A: 409 IDEMPOTENCY_KEY_CONFLICT
            end
        end
    end
```

**同一把鍵併發的處理**

| 情況 | 在哪裡排隊 | 結果 |
| ----- | ----- | ----- |
| 同 SKU、同內容 | `stock` 列鎖 | 後到的取得鎖後看到原紀錄，回第一次的結果 |
| 同 SKU、不同 `delta` 或 `reason` | `stock` 列鎖 | 後到的回 `409` |
| 不同 SKU | `adjustment_id` 唯一鍵 | 後到的等前一筆結束；前一筆提交則插入 0 列，回滾後回 `409`；前一筆回滾則正常生效 |
| 前一筆卡住超過 3 秒 | 上述任一處 | `503 SERVICE_UNAVAILABLE`，沒有任何變更，可用同一把鍵重試 |

* 每筆調帳只鎖一列 `stock`，等唯一鍵時對方不會反過來等這一列，所以不會死鎖。
* 一定要**先鎖列、再查鍵、再改庫存**。現行程式先寫流水再改庫存，改順序後 `movement_id` 才會與實際生效順序一致，前後數量才接得起來。
* 比對的是 `skuId`、`delta` 與去除前後空白後的 `reason`。操作者不參與比對；重送時回原紀錄的操作者。
* 流水的前值由「後值 − 增減」得出，後值取自條件更新的 `RETURNING`，不另外查詢。
* 找到庫存列但 `seller_id` 與 `catalog` 不同，代表資料錯誤而不是操作錯誤：回滾、寫 `ERROR` 日誌、回 `500 INTERNAL_ERROR`。

**為什麼不預先建列**：訂閱商品事件、在 SKU 建立時就寫一列 0／0，需要回填所有既有 SKU；事件送達前還是沒有列，所以「沒有列視為 0／0」的處理省不掉。

### 4.4 孤兒預留掃描

孤兒是指預留成功，但 `ordering` 在建立訂單前當機，之後沒有人送出 `release`。

```mermaid
sequenceDiagram
    participant J as 掃描工作（inventory）
    participant D as PostgreSQL
    participant L as CheckoutOrderLookup（ordering 實作）
    J->>D: 取一批 HELD：建立超過 45 分鐘，且超過期限 30 分鐘
    J->>L: 查這批 checkoutId 的訂單狀態（不持有任何鎖）
    alt 查詢失敗或結果沒有列出
        J->>J: 跳過，寫 WARN，下一輪再查
    else PAID 或之後的狀態
        J->>D: commit
    else CANCELLING、CANCELLED
        J->>D: cancelRestock
    else EXPIRED、NOT_FOUND
        J->>D: release
    else PENDING_PAYMENT
        J->>J: 跳過並告警：ordering 的逾時工作停擺
    end
```

```java
/** 由 ordering 實作。查不出結果必須丟例外，不可回 NOT_FOUND。 */
public interface CheckoutOrderLookup {
    Map<String, CheckoutOrderState> findStates(Collection<String> checkoutIds);
}

public enum CheckoutOrderState {
    PENDING_PAYMENT, PAID, CANCELLING, CANCELLED, EXPIRED, NOT_FOUND
}
```

* **「不存在」必須明確回 `NOT_FOUND`**。結果裡少了某個編號，一律當成查詢失敗並跳過，避免實作漏列就誤放已付款的庫存。`PAID` 包含備貨、出貨、完成等付款後的狀態。
* 查完到執行之間狀態可能改變，但每個動作都走第三節的轉換表，重新鎖定並判斷，所以不會誤放。例如預留已被 `reacquire` 轉為 `COMMITTED`，掃描的 `release` 就不動作。
* 每筆結帳一個交易，單筆失敗不影響其他筆。以 `(payment_deadline_at, checkout_id)` 往後翻頁，被跳過的不會擋住後面的。
* 建議每 5 分鐘一次、每批 100 筆。使用自己的執行緒，不佔用共用的 `@Scheduled` 執行緒。多個實例同時掃到同一筆也只會生效一次。

**啟用條件**：`mercato.inventory.orphan-scan.enabled` 預設 `false`。要同時符合以下三點才開啟：

1. `ordering` 已提供 `CheckoutOrderLookup` 的實作，並通過情境 B 的測試。
2. `ordering` 的逾時排程已上線。
3. 第十節的積壓指標已有資料可比對。

設定為 `true` 卻找不到實作時，應用程式啟動失敗，不可當成「訂單不存在」。

## 五、模組契約、事件與交易

### 5.1 `inventory.api`

| 方法或型別 | 變更 |
| ----- | ----- |
| `reserve(checkoutId, lines)` | 改為 `reserve(checkoutId, paymentDeadlineAt, lines)`，期限必填；檢查每個 SKU 1～99 件 |
| `ReserveResult` | `unavailableSkuId` 改為 `List<String> unavailableSkuIds`，依 `sku_id` 排序，只在 `OUT_OF_STOCK` 時有值 |
| `commit`、`release`、`reacquire` | 不變 |
| `cancelRestock` | `CommandResult.Outcome` 增加 `STOCK_LIMIT_EXCEEDED` |
| `adjustStock` | 保留，**只供測試與範例資料使用，不檢查權限、不寫審計**（與 `CatalogModuleApi` 的寫入方法相同）。`StockAdjustment` 增加 `actorId`、`correlationId`，並檢查 ±100,000 與 `reason` 5～500 字；結果增加 `STOCK_LIMIT_EXCEEDED` |
| `findStock`、`findInStockSkuIds`、`findReservationStatus` | 不變。只供顯示或判斷流程，不能用來決定能否售出 |
| `CheckoutOrderLookup`、`CheckoutOrderState` | 新增，見 [4.4](#44-孤兒預留掃描) |

`reserve` 的 `LINES_MISMATCH` 與 `CHECKOUT_CLOSED` 不會直接給買家看到：`checkoutId` 由 `ordering` 綁定 `Idempotency-Key`，內容不同時 `ordering` 會先擋下。仍然收到時由 `ordering` 處理，見[訂單設計 4.4](ordering.md#44-接手與補償)。

付款期限建議由 `ordering` 在預留前算好，存進 `checkout_sessions`，建立訂單時用同一個值。兩者若有些微差距，只影響積壓統計，不影響庫存正確性。

### 5.2 事件指令〔已實作〕

`ordering` 在更新訂單狀態的同一個交易，用 `OutboxWriter` 寫出指令，由 Relay 送到 `InventoryCommandConsumer`。`reserve` 與 `reacquire` 需要立即知道結果，直接呼叫 API。

| 事件名稱 | 對應操作 |
| ----- | ----- |
| `mercato.inventory.commit_reservation` | `commit` |
| `mercato.inventory.release_reservation` | `release` |
| `mercato.inventory.cancel_restock` | `cancelRestock` |

* Topic 是 `mercato.inventory.commands.v1`，只有庫存訂閱。`partitionKey` 與 `checkoutId` 都是結帳編號，同一筆結帳的指令因此有序。
* `schemaVersion` 為 `1`，`data` 為 `{"checkoutId": "chk_..."}`。`idempotencyKey` 每個指令唯一，例如 `{orderId}:v{aggregateVersion}:commit`。
* 每個事件一個交易，Inbox 紀錄（consumer group 為 `inventory`）與庫存變更一起提交或一起回滾。

| 結果 | 處理 |
| ----- | ----- |
| `APPLIED`、`UNCHANGED` | 成功 |
| `REJECTED`、`NOT_FOUND` | 算處理完成，不重試，不擋後續指令；寫 `ERROR` 日誌並遞增 `mercato_inventory_command_rejected_total`，需要人工查明 |
| `STOCK_LIMIT_EXCEEDED`〔新增〕 | 以 `NonRetryableEventException` 直接轉 `FAILED`；處理後人工重送 |
| 內容無法解析、版本不支援、名稱不認得、`partitionKey` 不符 | 以 `NonRetryableEventException` 直接轉 `FAILED` |
| 等鎖逾時、資料庫錯誤等其他例外 | 由 Relay 自動重試，用盡後轉 `FAILED` |

本次不新增對外事件，也不改既有契約。

### 5.3 交易、鎖與逾時

* **鎖順序**：先 `reservation`，再依 `sku_id` 排序的 `stock`。排序在 Java 進行，不受資料庫 collation 影響。調帳只鎖一列 `stock`，不碰 `reservation`。
* 呼叫端已有交易時，庫存操作在 savepoint 內執行，因此能與 Inbox 或審計一起提交；沒有交易時自行開啟。被拒絕時只回滾庫存部分。
* 列鎖會持有到外層交易結束。同一個交易只呼叫一次庫存指令，之後不可再等待外部系統。

| 逾時 | 現況 | 建議 |
| ----- | ----- | ----- |
| 等鎖 | 沒有設定。只有 JDBC `socketTimeout` 60 秒會中斷連線，比 Outbox 的租約 30 秒還長，等鎖期間租約就可能被別的實例接手 | 每次庫存寫入開頭執行 `SET LOCAL lock_timeout = '3s'`，與 `iam` 的帳號鎖一致 |
| 單句 SQL | 沒有設定 | 同時設 `SET LOCAL statement_timeout = '5s'`，要大於等鎖時間，才能分辨是哪一種逾時 |
| 整筆操作 | 沒有設定 | `lock_timeout` 是每次等鎖各算一次，50 個品項最壞會累加，因此最外層交易另設 10 秒上限 |

`SET LOCAL` 只影響目前交易，但會延續到外層交易結束。等鎖逾時對 HTTP 回 `503 SERVICE_UNAVAILABLE`；對事件是一般失敗，由 Relay 重試。V3 migration 不受這些設定影響。

## 六、權限

命名沿用 `<模組>:<資源>:<動作>`。

| 權限點 | 用途 | `SUPER_ADMIN` | `OPS_ADMIN` | 買家、訪客 |
| ----- | ----- | :-----: | :-----: | :-----: |
| `inventory:stock:adjust`〔已有種子資料〕 | 人工調帳 | ✓ | ✓ | |
| `inventory:stock:read`〔新增〕 | 查詢庫存數量與流水帳 | ✓ | ✓ | |

* 兩者都不是保留權限。查詢另立權限點，是因為之後的唯讀角色（例如客服、稽核）不該同時能調帳，與 `catalog:product:read`、`write` 分開的理由相同。
* `/api/v1/admin/**` 已限定員工 realm，買家的 Token 回 `403`。端點另以 `@PreAuthorize("hasAuthority('...')")` 檢查權限點。

**需要的 `iam` 變更**（依 [IAM 設計](iam.md#71-角色與權限矩陣)，新增權限點由使用它的 PR 附上 migration）：

1. 新的 migration `iam/V4__add_inventory_stock_read_permission.sql`：在 `permissions` 新增 `inventory:stock:read`（`is_reserved = false`），並在 `role_permissions` 指派給兩個角色；重複執行不可失敗。
2. `Permissions` 加常數，`TokenRolePermissions` 的對照同步增加。
3. 更新 `IamSchemaMigrationTest`、`TokenRolePermissionsTest` 與 [`iam.md`](iam.md) 的權限矩陣。
4. 審計欄位白名單增加 `stock`，見[第九節](#九審計)。

## 七、後台 API

前綴 `/api/v1/admin/inventory`。所有回應都是 `Cache-Control: no-store`。OpenAPI 由後端下一步產出，以下是邊界。

| 方法與路徑 | 權限點 | 說明 | 成功 |
| ----- | ----- | ----- | :-----: |
| `GET /stocks?skuIds=a,b` | `inventory:stock:read` | 批次查庫存，1 至 100 個 | 200 |
| `GET /stocks/{skuId}` | `inventory:stock:read` | 單一 SKU | 200 |
| `GET /stocks/{skuId}/movements?size=&cursor=` | `inventory:stock:read` | 流水帳，由新到舊 | 200 |
| `POST /stocks/{skuId}/adjustments` | `inventory:stock:adjust` | 人工調帳，必帶 `Idempotency-Key` | 200 |

沒有直接設定絕對數量的 API，也沒有修改或刪除流水的 API。

### 7.1 查詢庫存

回應欄位：`skuId`、`availableQty`、`reservedQty`、`totalQty`、`updatedAt`。

* `skuIds` 的格式與公開查詢相同：逗號分隔，每個符合 `[A-Za-z0-9_-]{1,64}`，重複的合併，順序依請求。回 `items[]`。
* 沒有庫存列時回 0／0，`updatedAt` 為 `null`。
* **批次查詢不檢查 SKU 是否存在**，不存在的也回 0／0。它的用法是：前端先用 `GET /api/v1/admin/catalog/products` 讓使用者選商品，再用 `GET /api/v1/admin/catalog/products/{productId}` 取得 SKU（清單不回 SKU），最後用這些 `skuIds` 查庫存。`inventory` 只回自己的資料，不跨模組 JOIN。
* 單一查詢沒有庫存列時，會向 `catalog.api` 確認，SKU 不存在回 `404 NOT_FOUND`。
* 數量只供顯示，讀取不加鎖，可能馬上改變。

### 7.2 流水帳

* 參數 `size` 1 至 100、預設 20；`cursor` 為上一頁的 `nextCursor`。回 `items[]`、`nextCursor`、`hasMore`。
* 排序 `movement_id` 由大到小。條件是 `sku_id = :skuId AND movement_id < :last`，直接用現有索引。流水只會新增，所以翻頁期間不會重複或遺漏，新的紀錄要回第一頁才看得到。
* 游標做法沿用 `catalog` 後台清單：Base64url 編碼，內含檢查碼並綁定 `skuId`；內容被改或用在別的 SKU 回 `400`。
* 每筆欄位：`movementId`（字串，避免前端整數精度問題）、`movementType`、`availableDelta`、`availableBefore`、`availableAfter`、`reservedDelta`、`reservedBefore`、`reservedAfter`、`checkoutId`、`adjustmentId`、`reason`、`actorId`、`correlationId`、`occurredAt`。
* SKU 不存在回 `404`；存在但沒有流水回空清單。

### 7.3 調帳

| 輸入 | 規則 |
| ----- | ----- |
| 標頭 `Idempotency-Key` | 必填，`[A-Za-z0-9_-]{1,64}`，對應 `adjustment_id`。每次新的調帳用新的 UUID；`500`、`503`、逾時或連線中斷後，同一份內容重試時用同一把 |
| `delta` | 必填，JSON 整數，不為 0，介於 −100,000 與 100,000。小數、字串、超出整數範圍都回 `400` |
| `reason` | 必填，規則與 `catalog` 後台相同：去除前後空白後 5 至 500 個 Unicode 字元，不可有控制字元，不截斷 |

不接受 `sellerId`，也不接受絕對數量；多出的欄位依現有 API 的做法處理。

回應欄位：`adjustmentId`、`movementId`、`skuId`、`delta`、`availableBefore`、`availableAfter`、`reservedQty`、`reason`、`actorId`、`occurredAt`。

* 第一次與重送的回應完全相同，都是 `200`。
* `availableAfter` 是**那次調帳當下**的數量。重送時庫存可能已經又變了，畫面要顯示目前庫存就再查一次。

## 八、錯誤碼

格式照 `mercato.md` 第六節。多個錯誤同時成立時，依下列優先序由上到下回第一個：`401 → 403 → 400 → 404 → 409`（鍵衝突、可售不足、總量超限）。`503` 與 `500` 不排順序，在哪一步故障就在哪一步回應。

例外：缺少必填標頭或 JSON 無法解析，同時又缺少權限點時，框架可能先回 `400`；此組合不斷言 `400` 與 `403` 先後，僅確認未執行調帳。

| 狀態與 `code` | 觸發條件 | 能否重試 |
| ----- | ----- | ----- |
| `401 UNAUTHENTICATED`（既有） | 沒登入或 Token 無效 | 重新登入後 |
| `403 FORBIDDEN`、`403 ACCOUNT_NOT_ACTIVE`（既有） | 沒有權限點、買家 Token、帳號已停用 | 否 |
| `400 INVALID_REQUEST`（既有） | 格式、數量、`reason`、游標、`skuIds` 不合規則；缺少 `Idempotency-Key`；結帳的 SKU 重複或不在 1～99 | 修正內容後再送 |
| `404 NOT_FOUND`（既有） | `catalog` 沒有這個 SKU | 否 |
| `409 IDEMPOTENCY_KEY_CONFLICT`（**新增**） | 同一把鍵已用於不同的 `skuId`、`delta` 或 `reason` | 否，換新的鍵 |
| `409 INSUFFICIENT_STOCK`（**新增**） | 負向調帳會讓可售小於 0。`details` 附 `availableQty` | 可，改數量要換鍵；原內容可用同一把鍵 |
| `409 STOCK_LIMIT_EXCEEDED`（**新增**） | 調帳後總量超過 10,000,000。`details` 附 `totalQty`、`limit` | 同上 |
| `409 OUT_OF_STOCK`（既有） | 結帳缺貨，由 `ordering` 回應。`details.items[]` 為 `skuId`、`requestedQty` | 調整購物車後重新結帳 |
| `429 RATE_LIMITED`（既有） | 只用於結帳；後台調帳目前沒有限流 | 稍後 |
| `503 SERVICE_UNAVAILABLE`（既有，不排順序） | 等鎖逾時、資料庫或授權查詢故障（在哪一步故障就在哪一步回應） | 可，用同一把鍵 |
| `500 INTERNAL_ERROR`（既有，不排順序） | 未預期的錯誤，含庫存列的賣家與 `catalog` 不同（在哪一步故障就在哪一步回應） | 查明後再處理 |

* **`IDEMPOTENCY_KEY_CONFLICT` 與結帳共用**：同鍵不同內容一律回 `409`，結帳也使用同一個代碼（2027-01-01 owner 決定），見[第十六節](#十六差異與已定事項)。
* **不沿用 `OUT_OF_STOCK` 表示調帳不足**：它代表買家缺貨，會用在前台提示與缺貨統計，混用會誤導。
* 可售數量只在後台的 `INSUFFICIENT_STOCK` 出現，不會出現在買家的回應。
* `inventory` 用自己的例外處理器產生這三個代碼，做法與 `catalog` 相同，不讓 `iam` 認識庫存的錯誤。

## 九、審計

透過 `iam.api` 的 `AuditLogWriter`，做法與 `catalog` 後台相同。

| 事件 | 寫入時機 | 內容 |
| ----- | ----- | ----- |
| 調帳成功 | 與庫存、流水**同一筆交易**，三者一起提交或回滾 | `action` 為 `STOCK_ADJUST`，`resource_type` 為 `stock`，`resource_id` 為 `skuId`；前後狀態含 `availableQty`、`reservedQty`；`metadata` 含 `delta`、`adjustmentId`、`movementId`；另有操作者、`reason`、`correlationId` |
| 調帳被拒（`404`、`409`） | 庫存交易回滾**之後**，獨立交易 | 結果為 `DENIED`，`metadata.code` 為錯誤碼，另含 `delta`、`adjustmentId` |
| 沒有權限（`403`） | 由 `iam` 既有機制處理 | 不需新增 |

* 重送成功不再寫一次審計，因為沒有新的變更。`400` 與查詢不寫。
* 預留、確認、釋放、回補、孤兒掃描不寫審計，流水帳就是紀錄；審計只記錄人的操作。
* **`iam` 的 `AuditFieldFilter` 要增加 `stock` 的白名單** `availableQty`、`reservedQty`，否則前後數量會被剔除。這一項要先合併或同時合併。
* 審計會遮蔽 `reason` 中像 Token 的內容，流水帳則存原文，而且無法刪除。畫面要提醒不要填個人資料或密碼。

## 十、觀測

商品、SKU、結帳編號、操作者都不可當標籤；要追查個案就查日誌、Trace 與審計。計數器在啟動時先以 0 註冊，並在交易提交後才遞增。

| 指標 | 標籤 | 說明 |
| ----- | ----- | ----- |
| `mercato_inventory_adjustments_total`〔新增〕 | `direction`：`in`、`out`；`size`：`normal`、`large` | 成功的調帳，重送不計。絕對值達 1,000 為 `large`，門檻可設定 |
| `mercato_inventory_overdue_held_reservations`〔新增〕 | 無 | 超過付款期限仍是 `HELD` 的筆數 |
| `mercato_inventory_oldest_overdue_held_seconds`〔新增〕 | 無 | 其中最舊的一筆已逾期幾秒；沒有則為 0 |
| `mercato_inventory_command_rejected_total`〔已實作〕 | 增加 `outcome`：`rejected`、`not_found` | 遲到的付款確認命中 `RELEASED`，或找不到預留 |
| `mercato_outbox_failed_total{topic}`〔已實作〕 | `topic="mercato.inventory.commands.v1"` | 指令轉 `FAILED`，含回補超過上限 |
| `mercato_outbox_oldest_pending_seconds{topic}`〔已實作〕 | 同上 | 指令積壓 |
| `mercato_inventory_orphan_scan_total`〔新增〕 | `result`：`committed`、`released`、`cancelled`、`skipped_pending`、`lookup_failed` | 孤兒掃描的處理結果 |
| `mercato_inventory_lock_timeouts_total`〔新增〕 | `operation`：`reserve`、`command`、`adjust` | 等鎖逾時 |
| `mercato_inventory_reconcile_mismatched_skus`〔新增〕 | 無 | 最近一次帳實核對不符的 SKU 數 |
| `mercato_inventory_reconcile_last_success_epoch_seconds`〔新增〕 | 無 | 最近一次成功完成核對的時間 |

兩個逾期指標比照 `OutboxBacklogMetrics`：每 30 秒查一次並快取，查詢失敗超過三個週期回 NaN，不可顯示成 0。每個實例回報同一份數字，跨實例取 `max`，不可加總。

| PRD 告警 | 試跑條件 | 門檻來源 |
| ----- | ----- | ----- |
| 單次大量調帳 | 5 分鐘內 `size="large"` 增加 ≥ 1 | PRD |
| 調帳過於頻繁 | 5 分鐘內總增加 > 20 | PRD |
| 逾時釋放積壓 | 最舊逾期 > 300 秒，持續 5 分鐘 | 試跑值 |
| 仲裁拒絕 | 5 分鐘內增加 ≥ 1 | 本設計建議 |
| 指令失敗 | 庫存 topic 的失敗數 5 分鐘內增加 ≥ 1 | 比照商品事件 |
| 帳實不符 | 不符數 > 0，或超過 26 小時沒有成功核對 | 本設計建議 |

`skipped_pending` 或 `lookup_failed` 持續增加，代表 `ordering` 的逾時工作或查詢有問題。目前 Grafana 只有 `iam` 與商品事件的規則，**庫存的告警一條都還沒有**，由 Dennis 新增。

## 十一、帳實核對

**第一句：庫存、流水加總、`HELD` 明細三者相符。** 有結果就是不符。

```sql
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
    OR s.reserved_qty <> COALESCE(h.held_sum, 0);
```

**第二句：每筆流水的「前」接得上前一筆的「後」。**

```sql
SELECT sku_id, movement_id, available_before, previous_available, reserved_before, previous_reserved
  FROM (
        SELECT sku_id, movement_id, available_before, reserved_before,
               LAG(available_after, 1, 0) OVER w AS previous_available,
               LAG(reserved_after, 1, 0)  OVER w AS previous_reserved
          FROM mercato_inventory.stock_movement
        WINDOW w AS (PARTITION BY sku_id ORDER BY movement_id)
       ) chain
 WHERE available_before <> previous_available
    OR reserved_before <> previous_reserved
 ORDER BY sku_id, movement_id;
```

* **實測**：正常資料兩句都是 0 列；直接改動 `stock`、插入接不上的流水，都能正確列出。30 萬筆流水、1,000 個 SKU 分別約 27 與 266 毫秒（本機容器）。
* **時機**：每天凌晨離峰一次；應用程式啟動 1 分鐘後也會核對一次（`mercato.inventory.reconcile.initial-delay`）；V3 升級後、還原備份後、孤兒掃描啟用前後各手動一次。每句都是單一 SQL，讀到同一時刻的資料，不需停機，也不加鎖。資料量變大後，改為只核對近期有流水的 SKU，每週再全量一次。
* **執行方式**：排程在應用程式內，用自己的執行緒。結果寫入指標，並以 `ERROR` 日誌列出 `skuId`（最多 100 個）與各項數字。

**不符時的處理**：不自動修正，自動改掉就失去線索。

1. 先記錄當下的核對結果，再查該 SKU 的流水、審計與近期部署或手動 SQL。
2. 由營運在 `catalog` 停售該 SKU，避免繼續賣出；已付款的訂單照常處理。
3. 判斷哪一邊錯。流水不能修改，通常以流水與 `HELD` 明細為準，修正 `stock`。
4. **不可用人工調帳修正不符**：調帳會同時改庫存與流水，差距不會消失。修正要用經 owner 核准的一次性 SQL，並保留紀錄。
5. 修正後重跑兩句核對，都是 0 列才恢復銷售。若是盤點發現實物與系統不同，但系統自己相符，才使用調帳。

## 十二、P2 演進

| 主題 | 影響 | 方向 |
| ----- | ----- | ----- |
| 多倉 | `stock` 主鍵改為 `(sku_id, warehouse_id)`，明細與流水都要加 `warehouse_id` | 先把既有資料放進預設倉。鎖順序改為 `sku_id`、`warehouse_id`。1,000 萬上限目前是單列 CHECK，多倉後無法用 CHECK 限制跨列總和，要先決定上限算每倉還是每個 SKU |
| 多賣家 | 明細與流水已有 `seller_id` | 權限改用 `requirePermission(code, sellerId)`，別家的 SKU 回 `404`；冪等鍵改為依賣家隔離 |
| 流水分區與歸檔 | 見下方 | 達到規模再做 |

**流水依時間分區時，三個唯一鍵都不能直接沿用**。PostgreSQL 規定分區表的主鍵與唯一鍵必須包含分區欄位，因此會變成：

| 現在 | 加上 `occurred_at` 之後 | 影響 |
| ----- | ----- | ----- |
| 主鍵 `(movement_id)` | `(movement_id, occurred_at)` | 可接受，`movement_id` 仍由同一個序列產生 |
| `uq_stock_movement_adjustment (adjustment_id)` | `(adjustment_id, occurred_at)` | **冪等失效**：同一把鍵在不同時間可以寫入兩次，重複加減 |
| `uq_stock_movement_checkout (checkout_id, sku_id, movement_type)` | 再加 `occurred_at` | 失去最後防線，只剩預留狀態的鎖與條件更新 |

* **方向**：分區前先建立不分區的 `stock_adjustment_key`，以 `adjustment_id` 為主鍵，保存比對內容與第一次的結果，與流水同交易寫入。結帳轉換的唯一性同樣移到不分區的小表，或明確接受只靠預留狀態保證。
* **不改用依 `sku_id` 雜湊分區**：可以保留結帳的唯一鍵，但 `adjustment_id` 仍不是全域唯一，而且無法用 `DETACH PARTITION` 歸檔舊資料。
* **trigger**：PostgreSQL 只會把 row trigger 自動套用到各分區，`TRUNCATE` 的 statement trigger 不會。每個分區都要另外建立，否則可以直接清空單一分區。
* **核對**：歸檔後流水加總不再等於庫存。因為每筆都有前後數量，可改為以「保留範圍內最早一筆的前值」當起點。

## 十三、盤點表與後端 PR

路徑省略共同前綴 `mercato-core/modules/inventory/src/main/java/io/github/joe830507/mercato/inventory/`。PR 編號 B1 至 B6 見 [13.2](#132-後端-pr-切法)。

### 13.1 程式與 PRD 的差距

| 檔案 | 現況 | 處置 | 需求 | PR |
| ----- | ----- | ----- | ----- | :-----: |
| `V2__create_stock_and_reservations.sql` | 四張表、非負與類型約束、唯一鍵都已具備 | 沿用，不可修改 | `INV-FR-001`、`004` | – |
| （新）`V3__harden_stock_ledger.sql` | 沒有總量上限、前後數量、操作者、trigger、付款期限 | 新增 | `INV-FR-003`、`005`、`009`，`INV-NFR-003` | B3 |
| `internal/InventoryRepository` `changeStock` | 防負數已有；沒有上限；`INTEGER` 相加可能溢位成 `500`；只回 `seller_id` | 修改：加上限、轉 `BIGINT`、回異動後數量 | `INV-FR-009`、`INV-NFR-002` | B3 |
| `internal/InventoryRepository` `updateReservationStatus` | 只用 `checkout_id` 更新，靠先前的 `FOR UPDATE` 保證正確 | 修改：加上前置狀態並檢查影響列數 | `INV-FR-004` | B3 |
| `internal/InventoryRepository` 寫流水的兩個方法 | 沒有前後數量、操作者、`correlationId` | 修改 | `INV-FR-005` | B3 |
| `internal/InventoryRepository` 的查詢方式 | **已部分套用 jOOQ**：有 starter、產生碼、`JooqCodegenTest`，`findInStockSkuIds` 已使用；其餘是 `JdbcClient`。PRD 原文「尚未套用」不正確，已修正 | 沿用。ADR-0012 規定既有程式不必改寫；新的批次查詢與流水分頁用 jOOQ | – | B3 重新產生、B4 使用 |
| `internal/InventoryService` `reserve` | 遇到第一個缺貨就停；重複 SKU 會拒絕；沒有 99 件上限，也沒有付款期限 | 修改：列出全部缺貨（B2）；加上限與期限（B3） | `INV-FR-003`、`008`、`009` | B2、B3 |
| `internal/InventoryService` 四種轉換 | 符合 ADR-0005，含空紀錄、亂序與 `reacquire` | 沿用；`cancelRestock` 增加超過上限的結果 | `INV-FR-004`、`007` | B3 |
| `internal/InventoryService` 鎖順序 | 先 `reservation` 再排序後的 `stock`，在 Java 排序 | 沿用；加上逾時設定 | `INV-FR-008`、`INV-NFR-002` | B3 |
| `internal/InventoryService` `adjustStock` | 冪等、防負數、併發同鍵都已正確；先寫流水後鎖庫存，`movement_id` 順序可能與生效順序不同 | 修改：先鎖列、再查鍵、再更新；結果含前後數量 | `INV-FR-006` | B3 |
| `api/StockAdjustment` | 只檢查非空與非 0 | 修改：±100,000、`reason` 5～500 字、操作者 | `INV-FR-006`、`009` | B3 |
| `api/ReserveResult` | 只有一個 `unavailableSkuId` | 修改為清單 | `INV-FR-003` | B2 |
| `api/InventoryModuleApi`、`CommandResult`、`AdjustmentOutcome` | 見 [5.1](#51-inventoryapi) | 修改 | `INV-FR-003`、`004`、`009` | B2、B3 |
| `internal/InventoryCommandConsumer` | 冪等、亂序、壞訊息、拒絕告警都已正確 | 修改：超過上限轉 `FAILED`；拒絕計數加標籤 | `INV-FR-004`、`INV-NFR-005` | B3、B5 |
| `internal/AvailabilityController` | 只回 `inStock`，不揭露數量，`no-store` | 沿用 | `INV-FR-001`、`002` | – |
| （新）後台查詢與調帳 | 沒有 HTTP API、沒有審計；`pom.xml` 沒有 `iam`、`catalog` 相依 | 新增 | `INV-FR-001`、`002`、`005`、`006`，`INV-NFR-004` | B4 |
| `iam`：權限點與審計白名單 | 只有 `inventory:stock:adjust`；`AuditFieldFilter` 沒有 `stock` | 新增 | `INV-FR-006` | B1 |
| （新）指標與帳實核對排程 | 只有拒絕計數器；核對只存在於測試 | 新增 | `INV-NFR-003`、`005` | B5 |
| （新）`api/CheckoutOrderLookup` 與掃描 | 沒有 | 新增，預設關閉 | `INV-FR-003` | B6 |
| 測試 `StockAdjustmentTest` 與 `app` 的整合測試 | 部分調帳的原因是 `test`，只有 4 個字 | 修改：新規則下會被拒 | `INV-FR-006` | B3 |
| 測試 `InventoryTestBase` | 每個案例後核對不變量 I1 至 I3 與流水加總；沒有清空流水表，因此不會被 trigger 擋住 | 沿用，增加前後數量的檢查 | `INV-NFR-003` | B3 |
| `arch-tests` 模組邊界 | 已禁止跨模組存取與循環 | 沿用 | `INV-NFR-001` | – |

`INV-FR-007`（停售不影響既有預留）不需改 `inventory`：預留、確認、釋放都不查 `catalog`；禁止新預留由 `ordering` 結帳前檢查商品狀態。

### 13.2 後端 PR 切法

| 順序 | PR | 內容 | 前置 |
| :-----: | ----- | ----- | ----- |
| B1 | `iam`：庫存讀取權限與審計白名單 | [第六節](#六權限)的四項變更 | 無 |
| B2 | 一次回報全部缺貨 | 取用 PR #19 的程式與測試，更新 `ReserveResult` | 無 |
| B3 | 流水帳強化與寫入規則 | V3 與所有寫入程式（必須同一個 PR）、上限、付款期限、鎖逾時、jOOQ 重新產生 | B2（都改 `reserve`） |
| B4 | 後台查詢與調帳 API | [第七節](#七後台-api)至[第九節](#九審計)與 OpenAPI | B1、B3 |
| B5 | 指標與帳實核對 | [第十節](#十觀測)、[第十一節](#十一帳實核對) | B3；調帳指標在 B4 之後才有資料 |
| B6 | 孤兒掃描 | 介面、掃描、關閉的開關；測試用替身實作 | B3、B5；**啟用**要等 `ordering` |

B1 與 B2 可以同時進行，B4 與 B5 也可以。B3 最大，但不可拆：只上 migration 會讓舊程式無法寫流水。

### 13.3 PR #19：一次回報全部缺貨

* **與 main 的衝突**：以 `a7e3eed` 對 `0ad2b73` 試合併，沒有衝突。但本 PR 重寫了 `docs/design/inventory.md`，合併後 PR #19 的文件段落會衝突。
* **可直接沿用**：`ReserveResult` 改為清單及其一致性檢查、`reserve` 繼續試完其餘品項、`InventoryModuleWiringTest` 的 `@DirtiesContext`，以及四組測試：5 個 SKU 的 31 種缺貨組合、200 筆併發搶兩個最後一件、被拒的結帳不影響別人、檢查途中補貨與釋放。
* **不沿用**：對 `docs/design/inventory.md` 的修改，內容已併入本文件 4.1。
* **建議處置**：由 B2 從最新 main 取用上述提交並保留作者，合併後由 owner 關閉 PR #19。

### 13.4 PR #22：ADR-0004、ADR-0005 修訂

以 `ea99801` 逐條對照 main 的 `OutboxRelay`、`OutboxWriter`、`OutboxRelayScheduler` 與 `InventoryService`。

| 條文 | 核對結果 | 處置 |
| ----- | ----- | ----- |
| 分區頭表已由 PR #17 合併、重送 API 已由 PR #15 合併 | 正確 | 併入 ADR-0004 |
| 過期租約要計入重試次數，超過上限轉 `FAILED`（D2） | 正確 | 併入 |
| 轉 `IDLE` 前用不阻塞的 `pg_try_advisory_xact_lock`，忙碌時延後 200 毫秒（D3） | 正確 | 併入 |
| 寫入端先讀分區狀態，必要時才 UPSERT；鎖持有到業務交易結束 | 正確 | 併入 |
| V1 到 V2 必須停機升級；啟動時與每 5 分鐘補建遺漏的分區（D1） | 正確 | 併入 |
| 約 100 個以上的鍵同在一個長交易會拖慢其他鍵 | 正確：每輪最多處理 `batch` 的兩倍，預設 100 次 | 併入 |
| `REPEATABLE READ` 可能出現 `40001`，或延遲約 5 分鐘 | 正確，兩種都已實測 | 併入並補上發生條件。**`OutboxRelay` 的註解寫「不會出現 `40001`」是錯的**，由後端另行修正 |
| 補建分區撞上業務交易而死鎖時，被中止的是對帳工作 | **錯誤**：實測兩種結果都會發生 | 改寫為任一方都可能被中止 |
| 角色名稱 `ADMIN`、`OPERATOR` | **過時**：已改為 `SUPER_ADMIN`、`OPS_ADMIN` 與權限點 | 以新名稱併入 |
| Grafana 告警「待 PR #21 合併」 | **過時**：main 已有 `iam` 與商品事件的規則，日誌匯出到 Loki 也已由 PR #81 完成；但庫存 topic 仍沒有規則 | 改寫為現況 |
| 只有三種庫存指令，移除 `CancelRestockIfCommitted` | 正確，程式沒有這個指令 | 併入 ADR-0005 |
| `CancelRestock` 遇到 `RELEASED` 只改狀態、先到時留空紀錄 | 正確 | 併入 |
| 把 ADR-0005 的日期由 12-27 改為 12-28 | 沒有依據 | 不採用，維持原日期並註明本次修訂 |

**建議處置**：本 PR 合併後，由 owner 關閉 PR #22。

## 十四、需求追溯

| 需求 | 設計位置 | PR |
| ----- | ----- | :-----: |
| `INV-FR-001` 單倉帳本 | [二](#二資料模型)、[7.1](#71-查詢庫存) | B4 |
| `INV-FR-002` 新 SKU 為 0／0 | [4.3](#43-人工調帳)、[7.1](#71-查詢庫存) | B4 |
| `INV-FR-003` 預留、期限、缺貨清單 | [4.1](#41-全有或全無的預留)、[4.2](#42-付款撞上逾時以及寬限期恢復)、[4.4](#44-孤兒預留掃描) | B2、B3、B6 |
| `INV-FR-004` 狀態與仲裁 | [三](#三預留狀態)、[4.2](#42-付款撞上逾時以及寬限期恢復) | B3 |
| `INV-FR-005` 不可修改的流水帳 | [2.3](#23-v3-migration-草案)、[2.4](#24-實測結果)、[7.2](#72-流水帳) | B3、B4 |
| `INV-FR-006` 人工調帳 | [4.3](#43-人工調帳)、[六](#六權限)、[7.3](#73-調帳)、[九](#九審計) | B1、B3、B4 |
| `INV-FR-007` 停售不影響既有預留 | [13.1](#131-程式與-prd-的差距)末段 | 不需改動，補測試 |
| `INV-FR-008` 排序與重複 SKU | [3.4](#34-數量限制)、[5.3](#53-交易鎖與逾時) | 已實作 |
| `INV-FR-009` 冪等與上限 | [3.4](#34-數量限制)、[4.3](#43-人工調帳) | B3 |
| `INV-NFR-001` 模組邊界 | [1.2](#12-元件與相依)、[7.1](#71-查詢庫存) | B4 |
| `INV-NFR-002` 併發與零超賣 | [5.3](#53-交易鎖與逾時) | B3 |
| `INV-NFR-003` 帳本完整性 | [2.3](#23-v3-migration-草案)、[十一](#十一帳實核對) | B3、B5 |
| `INV-NFR-004` 錯誤語意 | [八](#八錯誤碼) | B4 |
| `INV-NFR-005` 觀測與告警 | [十](#十觀測) | B5 |

## 十五、測試重點

整合測試使用 Testcontainers 的真實 PostgreSQL，每個案例結束後檢查不變量 I1 至 I3，以及第十一節的兩句核對。

**已有，必須持續通過**：1,000 個執行緒搶 1 件連續 5 輪；相反順序併發 100 輪；三種指令各兩次的 90 種順序；4 種狀態乘 4 種指令；事件重複、亂序、消費端中斷與 4 個 Relay 併發。

| 新增重點 | 要驗證的事 |
| ----- | ----- |
| migration | 有資料的 V2 升到 V3；帳不平時整份回滾；三種禁止操作與 `TRUNCATE ... CASCADE` 都失敗 |
| 總量上限 | 9,999,999、10,000,000、10,000,001；回補超過上限轉 `FAILED`，調降後重送成功且只回補一次；任何情況都沒有 `500` |
| 調帳冪等 | 同鍵同內容、同鍵不同 `delta`、不同 `reason`、不同 SKU 的併發；被拒後補貨再用同一把鍵；只差前後空白的 `reason` 視為相同 |
| 邊界 | `delta` 為 0、±100,000、±100,001、`1.5`、`"5"`；`reason` 為 4、5、500、501 字，含表情符號 |
| 流水順序 | 對同一個 SKU 混合調帳、預留、釋放併發，前後數量必須連續 |
| 逾時 | 另一個連線持有列鎖時，3 秒後回 `503`，且沒有任何變更；消費端則會重試 |
| 審計 | 審計寫入失敗時，庫存與流水一起回滾；重送不多寫一筆 |
| 權限 | 沒有讀取或調帳權限、買家 Token、停用帳號 |
| 孤兒掃描 | 45 分鐘前後 1 毫秒；六種訂單狀態、查詢失敗、結果漏列；掃描途中狀態改變；開啟但沒有實作時啟動失敗 |
| 停售 | SKU 停售後，既有預留仍可確認與釋放 |

情境 1 的 `409 OUT_OF_STOCK` 與沒有 5xx，要等結帳 API 完成才能從 HTTP 驗證。

## 十六、差異與已定事項

### 16.1 與 PRD 或其他文件的差異

| 位置 | 差異 | 處理 |
| ----- | ----- | ----- |
| `INV-FR-004` | 回補可從任何狀態進入終態 | PRD 1.3 已補註 |
| `INV-FR-003`、`004` | 逾時由 `ordering` 判定，`inventory` 不計時 | PRD 1.3 已補註 |
| `INV-FR-005`、`INV-NFR-003` | PRD 寫成一個涵蓋 `TRUNCATE` 的 trigger；PostgreSQL 必須分成兩個 | 效果相同，由本文件與 ADR-0014 說明 |
| `INV-FR-003` | PRD 舉例可列出可售數量；本設計不對買家提供 | 避免公開庫存數字 |
| `mercato.md`、ADR-0001、測試計畫 Q32 | 原寫孤兒清理「由 `ordering` 發起」；改為 `inventory` 掃描、`ordering` 實作查詢介面 | 本 PR 已同步改這三處文字，模組相依方向不變 |

### 16.2 已定事項

| # | 問題 | 決定 |
| :-----: | ----- | ----- |
| Q1 | 同鍵不同內容，結帳與調帳的狀態碼原本不一致 | 已統一為 `409 IDEMPOTENCY_KEY_CONFLICT`（2027-01-01 owner 決定），見[訂單設計](ordering.md#86-錯誤碼) |
| Q2 | 回補超過上限時，`OPS_ADMIN` 能調降庫存但不能重送事件 | 只有 `SUPER_ADMIN` 能重送事件，不放寬 `OPS_ADMIN` 權限 |
| Q3 | 逾時積壓的告警門檻，PRD 沒有定數值 | 採最舊逾期超過 300 秒、持續 5 分鐘。這是試跑值，上線後依實際流量校準 |
| Q4 | 資料庫執行帳號與 migration 帳號相同時，`REVOKE` 沒有意義 | 正式環境拆分執行帳號與 migration 帳號並 `REVOKE`，列為上線前必要工作，和 `audit_logs` 一起處理 |
| Q5 | 流水的 `reason` 無法刪除，可能被填入個人資料 | P0 以畫面提示不可填個人資料，不做內容偵測 |

## 十七、交接重點

**Joe**
* 從 B2、B3 開始。B3 的 migration 與寫入程式必須同一個 PR；調帳的順序是「先鎖列、再查鍵、再更新」。
* `ordering` 要做的事：檢查數量與品項數、預留前算好付款期限、缺貨時帶出需求數量、實作 `CheckoutOrderLookup`（查不出來要丟例外）。
* 順手修正 `OutboxRelay` 中關於 `REPEATABLE READ` 不會出現 `40001` 的註解。

**Hank**
* OpenAPI 依[第七節](#七後台-api)與[第八節](#八錯誤碼)，並把三個新錯誤碼登記到 `mercato.md` 第六節。
* 直接採用 [2.3](#23-v3-migration-草案) 的 V3，不要調換步驟；之後執行 jOOQ 重新產生。
* `iam` 的權限點與審計白名單（B1）先合併。

**Alex**
* 庫存列表先由商品清單選商品，再從商品詳情取得 SKU，用 `skuIds` 批次查庫存；商品與庫存兩段載入各自要有載入中與失敗的樣子。
* 調帳表單：明確分開「入庫」與「出庫」；絕對值達 1,000 要再次確認；`reason` 顯示字數，並提醒不可填個人資料、送出後不能修改。
* 開啟表單時產生一把 UUID。`500`、`503`、逾時或連線中斷後，同一份內容用同一把重試，內容改變就換新的。成功後重新查詢庫存。
* 流水類型要顯示中文名稱，並列出異動前後數量；沒有編輯或刪除按鈕。

**Dennis**
* 依[第十節](#十觀測)建立庫存告警，並更新值班手冊：回補超過上限、帳實不符、逾期積壓三種處理步驟。
* V3 需要停機；升級前先跑超量檢查，升級後跑兩句核對。
* 孤兒掃描的三個啟用條件都成立才打開開關。

**Mary**
* 測試矩陣依[第十四節](#十四需求追溯)與[第十五節](#十五測試重點)。併發案例判斷不變量，不要限定哪一方勝出。
* `INV-FR-004` 請依 PRD 1.3 的補註驗證，不要用「回補只能從 `COMMITTED`」當預期結果。
* 測試資料不能清空流水表，每個案例使用新的 SKU。
