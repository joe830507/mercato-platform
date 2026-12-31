# ADR-0003：防超賣採 PostgreSQL 條件式原子更新與排序防死鎖

- **狀態**：Accepted
- **日期**：2026-12-27（2026-12-31 依模組三設計修訂：總量上限、流水表名稱、拒絕重複 SKU）
- **對應版本 / 階段**：`mercato` v1.3 / P0a（批次一第 3 項：庫存）與 P0b（熱點壓測）
- **相關文件**：
  - [mercato.md](../mercato.md)（第一、六、十、十一節）
  - [p0a-test-plan.md](../p0a-test-plan.md)（第三節不變量 I1–I3、第四節情境 1 與 4、第六節第 3 項驗收）
  - [ADR-0005：支付、逾時與取消競態仲裁及庫存單向收斂狀態機](ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md)

---

## 背景與問題（Context）

庫存扣減是電商系統最直接攸關帳務與客訴的關鍵路徑。`mercato` 在 P0a 必須嚴格滿足三項庫存不變量（見 [p0a-test-plan.md](../p0a-test-plan.md) 第三節）：

- **I1**：`available_qty >= 0`、`reserved_qty >= 0`（絕不超賣）。
- **I2**：`reserved_qty` 恆等於所有 `HELD` 狀態預留紀錄的數量總和。
- **I3**：`available_qty + reserved_qty + COMMITTED 總量` 恆等於初始庫存加上後台調整總和。

在高併發與多商品結帳下，系統需同時應對以下核心難題：

1. **單一熱點搶購（情境 1）**：1,000 個併發請求同時搶購最後 1 件商品，必須恰好 1 筆成功、999 筆回傳 `409 OUT_OF_STOCK`，零 5xx 錯誤且絕不超賣。
2. **多商品原子預留與死鎖風險（情境 4）**：一筆結帳包含多個 SKU（例如 A、B、C），只要其中任一項庫存不足，整筆預留必須全部回滾、不可留下部分預留；同時當兩筆併發結帳以相反順序請求相同 SKU 集合（如 `[A, B]` 與 `[B, A]`）時，若未控制加鎖順序，資料庫會發生 AB-BA 死鎖（Deadlock）。
3. **錯誤語意與流量治理混淆**：高併發下若將限流直接回報為缺貨，會誤導買家與監控指標；若完全沒有短快取保護，已售罄的爆款商品仍會持續把無效寫入流量打到資料庫。

---

## 決策（Decision）

### 1. 以 PostgreSQL 條件式原子更新作為唯一庫存真相

庫存真相完全落於 `mercato_inventory` Schema（PostgreSQL；資料表為 `stock`、`reservation`、`reservation_line` 與流水帳 `stock_movement`），扣減預留採用單條**條件式原子更新（Conditional Atomic Update）**，將「檢查庫存是否足夠」與「扣減可用數並增加預留數」合併在資料庫行級排他鎖內一次完成：

```sql
UPDATE mercato_inventory.stock
   SET available_qty = available_qty - :qty,
       reserved_qty  = reserved_qty + :qty,
       updated_at    = :now
 WHERE sku_id = :skuId
   AND available_qty >= :qty;
```

- 應用層檢查受影響列數（`rowsAffected`）：若為 `1` 表示該 SKU 預留成功，隨即於同一本地交易內寫入 `mercato_inventory.reservation`（狀態 `HELD`）與 `mercato_inventory.stock_movement` 庫存流水帳；若為 `0` 則代表庫存不足（或沒有庫存列），記下該 SKU 並繼續檢查其餘品項，最後回滾整筆交易並一次回報全部缺貨的 SKU。
- 資料庫同時配置 `CHECK (available_qty >= 0)` 與 `CHECK (reserved_qty >= 0)` 作為最後一道硬約束兜底。

#### 總量上限 1,000 萬

單一 SKU 的 `available_qty + reserved_qty` 不可超過 10,000,000，條件更新與資料庫 CHECK 都要有。兩欄是 `INTEGER`，加總前先轉成 `BIGINT`，避免整數溢位變成 `500`：

```sql
UPDATE mercato_inventory.stock
   SET available_qty = available_qty + :availableDelta,
       reserved_qty  = reserved_qty + :reservedDelta,
       updated_at    = :now
 WHERE sku_id = :skuId
   AND available_qty::BIGINT + :availableDelta >= 0
   AND (:availableDelta + :reservedDelta <= 0
        OR available_qty::BIGINT + reserved_qty + :availableDelta + :reservedDelta <= 10000000)
RETURNING seller_id, available_qty, reserved_qty;

ALTER TABLE mercato_inventory.stock
    ADD CONSTRAINT chk_stock_total CHECK (available_qty::BIGINT + reserved_qty <= 10000000);
```

會增加總量的只有兩種操作：正向人工調帳，以及已付款取消的回補（`COMMITTED` → `CANCELLED_RESTOCKED`）。前者回 `409`；後者見 [ADR-0005](ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md)。預留、確認、釋放不改變或只減少總量，不受上限影響。

### 2. 多商品原子預留：單一交易＋依 `sku_id` 字典序排序防死鎖

當一次結帳包含多個 SKU 時：

1. 明細出現重複的 `sku_id` 一律拒絕，不合併；再按 `sku_id` **字典序由小到大排序（Deterministic Lock Ordering）**，排序在 Java 進行，不受資料庫 collation 影響。鎖的順序固定為先 `reservation`、再依序鎖 `stock`。
2. 在同一個 PostgreSQL 本地交易內，依序對每個 SKU 執行上述條件式原子更新與預留紀錄寫入。
3. 由於所有交易都以相同順序取得行鎖，從根源消除循環等待（Circular Wait），避免 AB-BA 死鎖。
4. 若序列中任一 SKU 回傳 `rowsAffected == 0`，仍以同一順序試完其餘 SKU（收集完整缺貨清單），最後整筆交易 `ROLLBACK`，所有先前已扣減的 SKU 自動還原，保證多商品預留的**全有或全無（All-or-Nothing）**。

### 3. 明確區分 API 限流（`429`）與缺貨（`409`）

Redis 在本系統中定位為「流量保護與短快取」，**絕不承擔庫存真相**：

| 情境 | HTTP 狀態與錯誤碼 | 責任層級 | 語意與前端行為 |
| :--- | :--- | :--- | :--- |
| 超過單用戶／單 SKU 請求配額或系統過載保護 | `429 RATE_LIMITED` | API 閘道／應用層 Redis 限流（`mercato:ratelimit:{scope}:{id}`） | 系統忙碌請稍後重試，**不代表商品已售罄** |
| PostgreSQL 條件更新受影響列數為 0，或命中有效售罄標記 | `409 OUT_OF_STOCK` | `inventory` 領域層 | 明確缺貨，引導買家調整購物車 |

在情境 1 的自動化驗收測試中，刻意關閉限流開關（讓 1,000 併發直達庫存層），藉以證明防超賣的正確性完全不依賴限流掩護。

### 4. 高熱度 SKU 售罄短快取與失效機制

為避免熱點商品售罄後仍持續衝擊 PostgreSQL 行鎖，導入輕量級售罄短快取：

- **Key 規範**：`mercato:inv:sku:{skuId}:soldout`（TTL 極短，例如 3–5 秒）。
- **寫入時機**：當條件更新確認 `available_qty == 0` 且無法滿足請求時，才標記該 SKU 為短暫售罄。
- **主動失效（Active Invalidation）**：任何會增加 `available_qty` 的事件——包含「逾時釋放（`Release`）」、「取消回補（`CancelRestock`）」與「後台補貨調整」——在 PostgreSQL 交易提交後，立即刪除 `mercato:inv:sku:{skuId}:soldout`。
- **雙重兜底**：即使 Redis 連線失敗或主動刪除遺漏，短 TTL 會在數秒內自然過期，不會造成永久假售罄；Redis 不可用時直接降級回查 PostgreSQL（Fail-Open to DB），不影響交易正確性。

---

## 放棄的方案與取捨理由（Alternatives Considered & Rejected）

| 放棄方案 | 放棄理由 |
| :--- | :--- |
| **純 Redis Lua 腳本預扣庫存** | 1. **雙寫一致性與資料遺失風險**：Redis 非同步主從複製在 Failover 時可能遺失剛扣減的紀錄；若先扣 Redis 再非同步落庫，進程崩潰會造成 Redis 與 PostgreSQL 庫存長期飄移。<br>2. **多商品與後續狀態機複雜度**：庫存預留須與 `mercato_inventory.reservation`、`stock_movement` 及 [ADR-0005](ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md) 的單向收斂狀態機強一致，放進 Redis 會迫使系統維護兩套狀態機與額外對帳修復工具。<br>3. **與 P0b 規模不匹配**：目標 200 RPS（80/20 分佈）下 PostgreSQL 條件更新已綽綽有餘，過早引入 Redis 庫存真相只會徒增故障點。 |
| **應用層樂觀鎖重試（`@Version` + Retry Loop）** | 在 1,000 併發搶單一 SKU 的熱點場景下，每次僅 1 筆成功，其餘 999 筆全部發生 `OptimisticLockException` 並觸發重試，形成嚴重的 **Retry Storm**，白白消耗應用執行緒、DB 連線與 CPU，使整體尾端延遲急劇惡化。條件式原子更新讓競爭收斂在單次 SQL 內完成，無需重試迴圈。 |
| **分散式鎖（Redis `SET NX` / Redlock）** | 分散式鎖無法提供強一致性保證（面臨 JVM GC Pause、網路分區與鎖過期後的腦裂寫入風險），且鎖粒度的持有時間涵蓋網路往返，吞吐量反而低於資料庫行鎖；即使加了分散式鎖，資料庫層仍必須保留條件更新兜底，形同疊床架屋。 |
| **長時間 `SELECT ... FOR UPDATE` 鎖行後再做外部呼叫** | 若在持有行鎖期間呼叫外部金流或進行耗時邏輯，會迅速耗盡資料庫連線池並引發級聯逾時。本決策嚴格要求預留交易僅包含純資料庫操作，與金流呼叫完全解耦。 |

---

## 影響與約束（Consequences & Guardrails）

### 正向影響

- 零雙寫難題：庫存數值、預留明細與流水帳全部在單一 PostgreSQL ACID 交易內完成，嚴格滿足不變量 I1–I3。
- 寫入路徑簡潔且可確定性驗證：不依賴外部快取存活即可保證不超賣，故障復原邏輯極為清晰。
- 排序加鎖從演算法層消滅多商品結帳死鎖。

### 成本與約束

- **單一極端熱點的資料庫吞吐上限**：所有對同一 `sku_id` 的寫入仍須在 PostgreSQL 單一行鎖上排隊；在極端秒殺（例如每秒數萬次搶單一 SKU）下，單行鎖會成為瓶頸。
- **交易必須極短**：任何在 `inventory` 預留交易內加入外部 RPC、網路呼叫或慢查詢的程式碼都屬於嚴重違規，必須在 Code Review 中禁止。
- **售罄快取僅為最佳化**：讀取售罄快取必須明確容忍數秒內的最終一致性（補貨當下極少數請求可能短暫看到缺貨，但絕不會導致超賣）。

---

## 驗證方式與重新評估門檻（Verification & Revisit Triggers）

### 驗證方式

- **情境 1（多人搶最後一件）**：關閉限流，以 1,000 併發搶購庫存 1 的 SKU，驗證恰好 1 筆成功、999 筆 `409 OUT_OF_STOCK`、零 5xx，且結束後滿足 I1–I3。
- **總量上限**：以 9,999,999、10,000,000、10,000,001 三個邊界驗證調帳與回補，並驗證不會出現整數溢位的 `500`。
- **情境 4（部分缺貨與相反順序防死鎖）**：3 個 SKU 中 1 個缺貨時驗證零部分預留；另以兩筆併發結帳以相反順序請求相同 SKU 集合，驗證零死鎖異常。
- **P0b 熱點壓測**：執行 1,000 併發搶單一熱點搭配其他一般商品下單的混合壓測，驗證不超賣、不崩潰且不拖垮非熱點商品的結帳延遲。

### 重新評估門檻（第三階段秒殺架構切換條件）

當系統進入真實高強度秒殺場景，且觀測到下列任一指標持續超標時，啟動第三階段「分桶庫存（Inventory Bucketing）或 Redis 資格排隊＋非同步落庫」架構升級：

1. **單一熱點 SKU 寫入需求超過單行鎖上限**：單一 SKU 持續寫入 TPS 超過 **1,000–2,000 RPS**，且售罄快取與 API 限流已無法吸收有效搶購流量。
2. **鎖等待嚴重劣化**：PostgreSQL 行鎖等待時間（`Lock:tuple` / `Lock:transactionid`）佔預留交易 p95 延遲超過 **50%**，或造成連線池使用率持續高於 **80%**。
3. **隔離需求**：即使透過 [ADR-0002](ADR-0002-modular-monolith-first-and-split-criteria.md) 將 `inventory` 拆為獨立服務與獨立資料庫後，單一熱點搶購仍影響同庫其他商品的結帳 SLA。
