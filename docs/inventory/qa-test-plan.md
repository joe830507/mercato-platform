# 庫存管理（Inventory）驗收測試計畫

> **目前狀態：2027-01-02 後端 B1～B6 與 LGTM 告警整體驗收（基準 `705d790`）＋`INV-QA-19` 跨事件追蹤重驗（基準 `c7a76a3`，PR `#121`）＋結帳後庫存與購物車跨事件追蹤補驗（PR `#123` / `4bdae49`，於 `2b0696f` 實測）：`INV-QA-01`～`INV-QA-18` 當期範圍通過；`INV-QA-19` 指標、告警、日誌與正式 Catalog API 及正式結帳 API（`POST /api/v1/checkouts` 同步庫存預留、同 Trace 購物車消費者 `OrderEventConsumer` `CONSUMER` span 與精準扣減、`Idempotency-Key` 重送冪等及收件人個資零外洩）皆驗證通過；未驗項目包含「購物車背景處理失敗或重試時的日誌對回原請求」（正常流程無日誌），以及尚無正式入口之庫存背景指令（付款後 `commit`、寬限期 `reacquire`、取消 `cancelRestock`、逾時 `release` 與正式孤兒掃描，標註為「未驗，等對應功能」）。詳見[705d790 驗收紀錄](../qa/inventory-705d790/README.md)、[c7a76a3 跨事件追蹤重驗紀錄](../qa/inventory-c7a76a3/README.md)、[4bdae49 結帳跨事件追蹤補驗紀錄](../qa/inventory-4bdae49/README.md)與[需求追蹤矩陣](qa-rtm.md)。**
> 原計畫基準為遠端 `main` 的 `ab559e9`（含 PRD v1.0、設計文件、後台 OpenAPI v0.1.0 與後台畫面規格 `ui-spec.md`）。`INV-QA-07` 情境 B、跨模組端到端結帳／退款子條件與 `INV-QA-20` 留待後續模組與前端交付時補驗。

## 執行與紀錄

| 階段 | 環境與資料 | 執行與門檻 |
| --- | --- | --- |
| 文件核對 | 對照 [PRD §一、三、四、七](prd-srs.md)（含 §1.3 補註）、[設計 §三～十一、十四～十七](../design/inventory.md)、[OpenAPI](../api/inventory-openapi.yaml)、[後台 UI 規格](ui-spec.md)、[mercato.md §六、十、十一](../mercato.md)、[ADR-0003](../adr/ADR-0003-postgresql-conditional-update-for-inventory.md)、[ADR-0005](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md)、[ADR-0014](../adr/ADR-0014-append-only-stock-ledger-as-adjustment-idempotency-record.md) | 核對 9 條 FR、5 條 NFR 及其子條件，確認每個案例可回查來源；設計與 PRD 差異列於末節。 |
| P0a 模組與 DB 整合（B1～B6） | 隔離的 PostgreSQL 18.7（Testcontainers）、正式 Flyway（含 V2→V3 升級驗證）、候選版 `inventory`／`iam`／`catalog` 模組、Outbox／Inbox 與 4 個併發 Relay、兩條以上獨立 DB 連線、可注入 `Clock`、`CheckoutOrderLookup` 替身、不同權限與狀態測試帳號。 | 執行 INV-QA-01～19 的當期模組與後台 API 部分；單靠 mock 無法驗收鎖序、Trigger、V3 回填與交易一致性。硬性預期逐項符合，失敗附缺陷與重驗證據。 |
| P0a 跨模組端到端（待 `ordering`／`payment`） | 接入 `ordering`（結帳、50 品項上限、15 分鐘逾時排程、正式 `CheckoutOrderLookup`）與 `payment`（退款補償）之整合環境。 | 補驗 INV-QA-03／04／06／07／08／16 中需由 `ordering`／`payment` 端到端串接之子條件（`409 OUT_OF_STOCK` HTTP、停售禁止新預留、寬限期失敗退款、正式孤兒掃描啟用）。 |
| P0b 壓測與故障演練 | 固定硬體規格、k6 壓測腳本、PostgreSQL＋LGTM 全套觀測堆疊。 | 補驗 INV-QA-20 的 1,000 併發熱點搶購 HTTP 壓測與結帳 200 RPS 基準。 |
| P1／P2 前端與演進 | 後台 React SPA、多倉／多賣家帳號、時間分區表歸檔環境。 | 於 UI 與後續階段交付時驗收 INV-QA-20 對應項目。 |

### 共用不變量、時間控制與紀錄紀律

1. **強制不變量與帳實核對**：每個整合測試案例結束後，須自動檢核不變量 **I1～I3**（`available_qty >= 0`、`reserved_qty >= 0`、`available_qty + reserved_qty <= 10,000,000`），以及[設計 §十一](../design/inventory.md#十一帳實核對)的兩句核對 SQL（庫存與流水加總及 `HELD` 明細三者相符；每筆流水「前」接得上前一筆「後」），結果皆須為 0 列。
2. **不清空流水表**：`stock_movement` 具 append-only Trigger 保護，測試不可清空流水表；每個案例使用獨立新 SKU 隔離資料。
3. **併發斷言原則**：所有併發競態案例僅斷言不變量、單一勝出與合法最終狀態，不綁定哪一方必須勝出。
4. **時間控制與條件等待**：程式內的整合測試（15 分鐘付款期限、30 分鐘寬限期、45 分鐘孤兒掃描門檻等）**一律使用可注入的 `Clock`** 推進時間，非同步事件收斂使用 **Awaitility** 條件等待，**嚴禁使用 `Thread.sleep`** 避免偶發失敗。**適用例外**：接 Grafana LGTM 之告警驗證（INV-QA-19）為實際執行的服務，且 Grafana 的「持續 5 分鐘」條件依真實時間計算，不適用程式內可注入 `Clock`，改以期限已過的測試資料搭配真實等待驗證。
5. **執行紀錄**：每次實測記錄案例 ID、commit SHA、環境版本、測試資料識別、操作者、UTC 時間、步驟、實際值、證據位置與通過／失敗／受阻判定，並以同一 `correlationId` 串聯 HTTP、DB、流水帳、審計與 LGTM 日誌／Trace。

### 預留狀態機與仲裁對齊圖

對齊 [PRD §1.3 補註](prd-srs.md#13-名稱對照與設計差異sasd-補註) 與 [設計 §三](../design/inventory.md#三預留狀態)（PRD 用語 `RESERVED`＝`HELD`、`RESTOCKED`＝`CANCELLED_RESTOCKED`）：

```mermaid
stateDiagram-v2
    [*] --> HELD : reserve 成功（available -= n, reserved += n）
    HELD --> COMMITTED : commit / reacquire（reserved -= n）
    HELD --> RELEASED : release（reserved -= n, available += n）
    HELD --> CANCELLED_RESTOCKED : cancelRestock（reserved -= n, available += n）
    COMMITTED --> CANCELLED_RESTOCKED : cancelRestock（available += n，受 10M 上限約束）
    RELEASED --> COMMITTED : reacquire 寬限期有貨（available -= n，流水 REACQUIRE）
    RELEASED --> CANCELLED_RESTOCKED : cancelRestock（庫存不變，無流水）
    [*] --> RELEASED : release 先到（空紀錄，擋住遲到 reserve）
    [*] --> CANCELLED_RESTOCKED : cancelRestock 先到（空紀錄，擋住遲到 reserve）
    CANCELLED_RESTOCKED --> [*]
```

## 驗收案例

下列 409 名稱均指回應的業務 `code`；所有 HTTP 錯誤共用 INV-QA-18 的 RFC 9457 與優先序檢查。

<a id="inv-qa-01"></a>

### INV-QA-01 單倉帳本、新 SKU 預設零庫存與公開可售查詢

- **前提與步驟**　檢視 `mercato_inventory.stock` Schema；於 `catalog` 建立新 SKU（不寫入庫存列）。分別以訪客／買家匿名呼叫 `GET /api/v1/inventory/availability?skuIds=...`、以授權員工呼叫 `GET /api/v1/admin/inventory/stocks/{skuId}`，並呼叫 `reserve`。接著透過後台人工調帳入庫正向數量，重跑上述查詢與預留。
- **預期**　資料表為單倉模型（每個 SKU 一列，無 `warehouse_id`）。新 SKU 未入庫前不預先建列：公開查詢回 `inStock: false` 且不揭露任何數量、含 `Cache-Control: no-store`；後台單一查詢回 `availableQty=0, reservedQty=0, totalQty=0, updatedAt=null`；`reserve` 回 `OUT_OF_STOCK`。入庫後 `inStock: true` 且可成功預留，全程滿足 `totalQty = availableQty + reservedQty` 與非負不變量。
- **可查證據**　Schema 定義、公開與後台回應快照、`reserve` 結果、調帳前後 DB 紀錄。

<a id="inv-qa-02"></a>

### INV-QA-02 後台庫存批次與單一查詢 API 契約

- **前提與步驟**　準備有庫存列（含預留量）、已建檔但無庫存列、以及不存在於 `catalog` 的三類 SKU。呼叫 `GET /api/v1/admin/inventory/stocks?skuIds=...` 測 1／100／101 個、含重複 ID（如 `sku_01,sku_02,sku_01`）、缺漏 `skuIds`、含空項（`a,,b`）及非法字元。再呼叫 `GET /api/v1/admin/inventory/stocks/{skuId}` 測有列、無列但存在於 `catalog`、不存在於 `catalog` 與路徑格式不符。另於另一連線持有 `stock` 列鎖時呼叫查詢。
- **預期**　批次查詢依首次出現順序去重、不查 `catalog`，無列與未知 SKU 均回 `0/0/0` 與 `updatedAt: null`；缺漏、空項、非法格式或去重後超過 100 個回 `400 INVALID_REQUEST`。單一查詢無列時向 `catalog.api` 確認，存在回 `0/0/0`、`updatedAt: null`，不存在或格式不符回 `404 NOT_FOUND`。讀取不加鎖（不被寫鎖阻塞），所有回應必帶 `Cache-Control: no-store` 與 `X-Correlation-Id`。
- **可查證據**　各輸入組合 HTTP 回應、標頭清單、併發持鎖下讀取耗時。

<a id="inv-qa-03"></a>

### INV-QA-03 全有或全無多品項預留與完整缺貨清單

- **前提與步驟**　驗證加入購物車不觸發預留。備妥 5 個 SKU，針對 31 種非空缺貨組合（含無庫存列 SKU）呼叫 `reserve(checkoutId, paymentDeadlineAt, lines)`；另執行 200 筆併發搶購兩個最後 1 件 SKU，並於檢查途中交錯執行補貨與釋放。待 `ordering` 結帳 API 就緒後，透過 HTTP 發起多品項缺貨結帳。
- **預期**　任一 SKU 缺貨即整筆回滾，所有 SKU 的 `available_qty`、`reserved_qty`、`reservation`、`reservation_line` 與 `stock_movement` 維持原狀（零部分預留），且 `ReserveResult.unavailableSkuIds` 一次完整回報該次嘗試所有缺貨 SKU（依 `sku_id` 昇冪排序），被拒結帳不影響其他成功結帳。待 `ordering` 端到端驗證：`409 OUT_OF_STOCK` 之 `details.items[]` 僅含 `skuId` 與 `requestedQty`，**絕不揭露可售剩餘數量**，且呼叫 `reserve` 時外層無訂單交易。
- **可查證據**　31 種組合矩陣、200 併發結果統計、回滾前後 DB 快照、結帳 HTTP 409 回應（待 `ordering`）。

<a id="inv-qa-04"></a>

### INV-QA-04 預留輸入驗證、數量邊界與 `checkout_id` 冪等

- **前提與步驟**　對 `reserve` 分別送出：單筆含重複 `sku_id`；數量為 `0`、`-1`、`1`、`99`、`100`；缺少 `paymentDeadlineAt`。成功建立預留後，以同 `checkout_id` 重送：(1) 相同明細與不同 `paymentDeadlineAt`、(2) 不同 SKU 或不同數量、(3) 已進入空紀錄或終態的 `checkout_id`。另驗證資料庫中既有超過調降後上限的舊預留明細可透過 `ReservationLine` 正常讀出。待 `ordering` 補驗單次結帳 50／51 種 SKU。
- **預期**　重複 `sku_id`、數量不在 `1`～`99` 或缺期限均拒絕（HTTP 端對應 `400 INVALID_REQUEST`，不靜默合併）；`1` 與 `99` 通過，且 99 上限檢查在 `reserve` 入口而非 `ReservationLine` 建構子。同 `checkout_id` 同明細重送回 `ALREADY_RESERVED`、不重複扣庫存且保留首次 `payment_deadline_at`；品項或數量不同回 `LINES_MISMATCH`（`ordering` 轉 `409`）；已關閉或空紀錄回 `CHECKOUT_CLOSED`。51 種 SKU 由 `ordering` 回 `400`。
- **可查證據**　輸入邊界表、`ReserveResult` 與 HTTP 狀態、預留列 `payment_deadline_at` 比對。

<a id="inv-qa-05"></a>

### INV-QA-05 預留狀態機、條件更新 CAS 與取消回補亂序（依 PRD §1.3 補註）

- **前提與步驟**　建構 5 種初始態（`HELD`、`COMMITTED`、`RELEASED`、`CANCELLED_RESTOCKED`、無紀錄）× 4 種指令（`commit`、`release`、`cancelRestock`、`reacquire`）完整轉換矩陣，以及三種非同步指令（`commit`、`release`、`cancelRestock`）各投遞兩次之 90 種排列順序。特別覆蓋取消比付款確認先到（`cancelRestock` 早於 `commit`）、以及 `release`／`cancelRestock` 早於 `reserve` 的亂序情境。以故障注入檢核 `updateReservationStatus` 之 SQL 必帶 `WHERE checkout_id = :id AND status = :expected` 且檢查影響列數 = 1。
- **預期**　嚴格符合[設計 §3.2 轉換表](../design/inventory.md#32-轉換表)：**`cancelRestock` 不限從 `COMMITTED` 開始**，可從任何狀態進入終態 `CANCELLED_RESTOCKED`（`HELD` 退回預留並寫 `CANCEL_RESTOCK`、`COMMITTED` 加回可售並寫 `CANCEL_RESTOCK`、`RELEASED` 只改狀態且無流水、無紀錄則建立 `CANCELLED_RESTOCKED` 空紀錄）；取消先到後再收到遲到 `commit` 回 `UNCHANGED` 不扣庫存。`release`／`cancelRestock` 先到留下空紀錄，阻擋遲到 `reserve`（回 `CHECKOUT_CLOSED`）。`RELEASED` 收到 `commit` 回 `REJECTED` 不自動扣回。90 種排列順序的最終庫存與帳實核對完全一致。
- **可查證據**　5×4 狀態轉換矩陣、90 種順序測試報告、SQL 綁定與受影響列數驗證、流水帳快照。

<a id="inv-qa-06"></a>

### INV-QA-06 付款與 15 分鐘逾時併發仲裁及 30 分鐘寬限期 `reacquire`

- **前提與步驟**　使用可注入 `Clock` 控制建單時間、`payment_deadline_at`（+15 分鐘）與寬限期（期限後 +30 分鐘），嚴禁 `Thread.sleep`。驗證 `inventory` 不因 `Clock` 跨過 15 分鐘而自行釋放 `HELD`。以併發屏障讓 `commit` 與 `release` 同毫秒競爭同一 `HELD` 預留。再測寬限期內 `reacquire`：(1) 仍在 `HELD`（`release` 尚未到）→ 之後再送遲到 `release`、(2) 已 `RELEASED` 且庫存足夠、(3) 已 `RELEASED` 但已被他人買走（缺貨）、(4) `RELEASED` 空紀錄、(5) `CANCELLED_RESTOCKED`、(6) 已 `COMMITTED`。待 `ordering`／`payment` 交付後補驗逾時與付款併發及缺貨自動退款端到端流程。
- **預期**　`Clock` 超過 15 分鐘時 `inventory` 保持 `HELD`（逾時由 `ordering` 仲裁）。併發競爭下僅一方勝出，若 `commit` 勝出則遲到 `release` 為 `UNCHANGED`；若 `release` 勝出則遲到 `commit` 為 `REJECTED`。`reacquire` 行為：`HELD` 直轉 `COMMITTED`（寫 `COMMIT` 流水）且後續遲到 `release` 不動作；`RELEASED` 有貨直轉 `COMMITTED`（不回 `HELD`，寫 `REACQUIRE` 流水），缺貨回 `OUT_OF_STOCK` 且維持 `RELEASED`；空紀錄回 `NOT_FOUND`；`CANCELLED_RESTOCKED` 回 `REJECTED`；`COMMITTED` 回 `UNCHANGED`。
- **可查證據**　`Clock` 時間點紀錄、雙連線併發時序、`reacquire` 各分支回應與流水明細、待補之 `ordering`/`payment` 退款證據。

<a id="inv-qa-07"></a>

### INV-QA-07 孤兒預留掃描與 `CheckoutOrderLookup` 安全護欄

- **前提與步驟**　使用可注入 `Clock` 建立 `HELD` 預留，分開驗證兩個門檻（避免預設 15 分鐘期限讓「建立滿 45 分鐘」與「超過期限 30 分鐘」落於同一時間點而漏測其一）：
  1. **雙條件分開驗證**：(a) 建立滿 45 分鐘但尚未超過 `payment_deadline_at` 30 分鐘（例：`payment_deadline_at = created_at + 20m`，於建立後 46 分鐘掃描）；(b) 已超過 `payment_deadline_at` 30 分鐘但建立未滿 45 分鐘（例：`payment_deadline_at = created_at + 5m`，於建立後 40 分鐘掃描）；(c) 兩個條件皆成立之門檻前後 1 毫秒。
  2. **狀態與查詢異常**：以 `CheckoutOrderLookup` 替身覆蓋全部 6 種 `CheckoutOrderState`（`PAID`、`CANCELLING`、`CANCELLED`、`EXPIRED`、`NOT_FOUND`、`PENDING_PAYMENT`）、查詢拋出例外、以及回傳 Map 刻意漏列某 `checkoutId`。
  3. **翻頁跳過、併發與啟動防護**：建立逾 100 筆符合掃描條件的 `HELD` 預留，讓前 100 筆全數被跳過（如 `PENDING_PAYMENT` 或查詢漏列），第 101 筆為 `EXPIRED`／`NOT_FOUND`；另測查完訂單到執行釋放間該預留已被 `reacquire` 轉 `COMMITTED`、批次中單筆失敗、多實例同時掃描，以及設定 `mercato.inventory.orphan-scan.enabled=true` 但無 `CheckoutOrderLookup` Bean 時啟動應用。待 `ordering` 實作正式 `CheckoutOrderLookup` 後補驗情境 B。
- **預期**　僅單一條件成立（(a) 或 (b)）或任一條件差 1 毫秒者皆不被掃描；雙條件皆成立後：`PAID` 執行 `commit`、`CANCELLING`/`CANCELLED` 執行 `cancelRestock`、`EXPIRED`/`NOT_FOUND` 執行 `release`、`PENDING_PAYMENT` 跳過並記告警與遞增 `skipped_pending`。查詢拋例外或 Map 漏列均視為失敗並跳過（寫 `WARN`、遞增 `lookup_failed`），**絕不當成 `NOT_FOUND` 誤放庫存**。前 100 筆全被跳過時，以 `(payment_deadline_at, checkout_id)` 翻頁後**第 101 筆仍正常處理**不被擋住。中途已轉 `COMMITTED` 時 `release` 成為 No-Op；單筆失敗不影響後續筆；多實例只生效一次；開啟開關卻缺實作時應用啟動失敗。
- **可查證據**　兩組單條件與 ±1 ms 門檻紀錄、6 狀態與失敗注入矩陣、101 筆翻頁處理紀錄、啟動失敗日誌、指標 `mercato_inventory_orphan_scan_total`。

<a id="inv-qa-08"></a>

### INV-QA-08 高併發防超賣與多 SKU 昇冪鎖序防死鎖

- **前提與步驟**　(1) 1,000 個執行緒併發搶購最後 1 件 SKU，連續執行 5 輪（待 `ordering` 結帳 API 完成後關閉限流補驗 HTTP 端 1,000 併發）；(2) 兩組以上執行緒以相反 SKU 順序（如 `[SKU-A, SKU-B]` vs `[SKU-B, SKU-A]`）併發執行預留、確認、釋放與回補，連續 100 輪；(3) 多執行緒對同一 SKU 同時混合執行人工調帳、預留與釋放。
- **預期**　1,000 搶 1 每輪恰好 1 筆成功、999 筆 `OUT_OF_STOCK`，零超賣、零 `5xx`。相反順序 100 輪因應用層在 Java 依 `sku_id` 昇冪排序（不受 DB collation 影響）取得鎖，零 PostgreSQL 死鎖（`40P01` 為 0）。混合操作因調帳改為「先鎖列、再查鍵、再更新」，`movement_id` 順序與實際生效順序一致，每筆流水前後數量完全連續且帳實相符。
- **可查證據**　5 輪與 100 輪統計報表、PostgreSQL 錯誤／死鎖計數、混合併發後流水鏈連續性核對結果（0 列異常）。

<a id="inv-qa-09"></a>

### INV-QA-09 交易鎖逾時（3s `lock_timeout`、10s 整筆上限）與故障降級

- **前提與步驟**　(1) 以獨立 DB 連線對目標 SKU 執行 `SELECT ... FOR UPDATE` 持鎖不釋放，分別發起：**`reserve` 預留**、後台人工調帳 API、以及 Outbox 庫存指令消費（`commit`／`release`），以 Awaitility 等待消費端重試並在釋放鎖後觀察恢復。(2) **外層交易 10 秒上限驗證**：準備 5 個 SKU 的多品項 `reserve`，由其他連線依序分別持有各 SKU 的 `stock` 列鎖約 2.5 秒後釋放（每筆等鎖皆低於單句 3 秒 `lock_timeout`，但多 SKU 累計等鎖超過 10 秒）。(3) 模擬 DB／授權查詢中斷，以及刻意讓 `stock.seller_id` 與 `catalog` 該 SKU 的 `seller_id` 不一致後呼叫調帳。
- **預期**　庫存寫入交易開頭設定 `SET LOCAL lock_timeout = '3s'` 與 `statement_timeout = '5s'`、外層交易上限 10 秒。`reserve` 等鎖超過 3 秒失敗並回滾、遞增 `mercato_inventory_lock_timeouts_total{operation="reserve"}`；調帳等鎖超過 3 秒回 `503 SERVICE_UNAVAILABLE`、零資料變更、遞增 `operation="adjust"`，且釋放鎖後以**原 `Idempotency-Key`** 重試可成功；消費端等鎖逾時遞增 `operation="command"` 並由 Relay 自動重試，鎖釋放後收斂成功。多 SKU 累計等鎖超過 10 秒時外層交易中止並整筆回滾，零部分預留。DB 或授權故障回 `503 SERVICE_UNAVAILABLE`。賣家不一致時回滾、記 `ERROR` 日誌並回 `500 INTERNAL_ERROR`。
- **可查證據**　三種操作（`reserve`/`adjust`/`command`）等鎖逾時耗時與指標、多 SKU 累計超 10 秒回滾紀錄、HTTP 503／500 回應、重試成功快照。

<a id="inv-qa-10"></a>

### INV-QA-10 不可竄改流水帳（Append-only Trigger）與唯讀分頁查詢

- **前提與步驟**　依序觸發 6 種流水類型（`ADJUST`、`RESERVE`、`COMMIT`、`RELEASE`、`REACQUIRE`、`CANCEL_RESTOCK`）與一次強制回滾的異動。以應用資料庫角色直接對 `mercato_inventory.stock_movement` 執行 `UPDATE`、`DELETE`、`TRUNCATE` 及 `TRUNCATE mercato_inventory.stock CASCADE`。透過 `GET /api/v1/admin/inventory/stocks/{skuId}/movements` 測首頁預設 `size=20`、`size=1`、`size=100`、`size=0`、`size=101`、連續翻頁至末頁（中途插入新流水）、竄改 `cursor`、拿 SKU-A 的 `cursor` 查 SKU-B、不存在的 SKU 與存在但無流水的 SKU；核對 OpenAPI 與路由無修改／刪除流水入口。
- **預期**　6 種異動均於同交易寫入完整欄位（`movementId` 為十進位字串、`Before + Delta = After`、`checkoutId`/`adjustmentId` 二擇一、`actorId`、`correlationId`、`occurredAt`），回滾不留流水。`UPDATE`、`DELETE`、`TRUNCATE` 與 `TRUNCATE stock CASCADE` 均遭雙 Trigger（`trg_stock_movement_prevent_mutation`、`trg_stock_movement_prevent_truncate`）拒絕。分頁依 `movementId` 遞減，翻頁不重不漏（新流水僅重查首頁可見），末頁 `nextCursor=null, hasMore=false`；非法 `size` 或竄改／跨 SKU 游標回 `400 INVALID_REQUEST`；不存在 SKU 回 `404 NOT_FOUND`；無流水回空清單。
- **可查證據**　6 類型流水 JSON、DB Trigger 例外訊息、翻頁 ID 集合比對、OpenAPI 路由清單。

<a id="inv-qa-11"></a>

### INV-QA-11 V2 升 V3 Migration、歷史負數流水回填與帳實核對

- **前提與步驟**　在真實 PostgreSQL 18.7 先套用 V1、V2，植入合法歷史資料：含既有 `HELD` 預留、調帳與系統流水，以及模擬升級前先寫流水後鎖列造成的**歷史負數前後數量流水**（中間值為負但最終加總與 `stock` 相符）；執行 `V3__harden_stock_ledger.sql` 並查詢 `GET /movements`。另於**獨立且用完即丟的資料庫**建置異常破壞情境：(1) `stock` 與流水加總不符或 `available_qty + reserved_qty > 10,000,000` 後執行 V3；(2) V3 升級完成後，透過獨立測試 DB 分別注入「手動改動 `stock`」與「插入斷鏈流水」並執行[設計 §十一](../design/inventory.md#十一帳實核對)兩句帳實核對 SQL 及應用內核對排程（**註：上述故意破壞情境使用獨立用完即丟資料庫，不適用共用規則 1「每案結束核對為 0 列」**）。
- **預期**　合法資料升 V3 成功：`HELD` 回填 `payment_deadline_at = created_at + 15m`；歷史調帳 `actor_id = 'UNKNOWN'`、其餘 `'SYSTEM'`；歷史負數前後數量成功回填（因不對前後數量加 `>= 0` CHECK）且 API 可正常回傳；`chk_stock_total`、`chk_stock_movement_balance`、`chk_stock_movement_reason` 與雙 Trigger 啟用（`tgenabled = 'O'`）。帳不平或超 10M 時 V3 整份回滾並停在 V2（不殘留新欄位）。正常資料兩句核對皆 0 列、指標 `mismatched_skus = 0`；獨立 DB 注入不符時精準列出 `skuId`、記 `ERROR` 日誌並更新不符指標（不自動修正資料）。
- **可查證據**　Flyway history、升級前後資料與歷史負數流水 API 回應、`pg_trigger` 查詢、回滾日誌、核對 SQL 與指標輸出。

<a id="inv-qa-12"></a>

### INV-QA-12 後台 Delta 人工調帳功能、禁止覆寫與下架 SKU 調帳

- **前提與步驟**　對正常上架 SKU 呼叫 `POST /api/v1/admin/inventory/stocks/{skuId}/adjustments` 執行正向入庫與負向出庫（SKU 同時保有 `reservedQty > 0`），並於請求 body 夾帶多餘欄位（`sellerId`、絕對數量 `availableQty`）；檢視 OpenAPI 與路由確認無絕對值覆寫端點。再執行負向調帳使 `availableQty + delta < 0`。接著將 SKU 停售（`INACTIVE`）、將商品下架（`INACTIVE`）與封存（`ARCHIVED`），分別執行調帳；另對 `catalog` 不存在的 SKU 呼叫調帳。
- **預期**　正負調帳均只改變 `availableQty`、`reservedQty` 不變，夾帶的 `sellerId` 與絕對數量不生效；回應含 `adjustmentId`、`movementId`、`availableBefore`、`availableAfter`、`reservedQty`、`reason`、`actorId`、`occurredAt`。可售不足回 `409 INSUFFICIENT_STOCK`（不部分扣減、不寫流水），且 `details.availableQty` 為**拒絕當下（調帳前）的現值**。已停售 SKU、已下架與已封存商品皆可正常調帳；`catalog` 查無此 SKU 回 `404 NOT_FOUND`。
- **可查證據**　各狀態 SKU 調帳請求／回應、409 `details.availableQty` 與 DB 現值比對、流水帳紀錄。

<a id="inv-qa-13"></a>

### INV-QA-13 人工調帳 `Idempotency-Key` 全域冪等與併發衝突

- **前提與步驟**　測缺少 `Idempotency-Key` 或非法格式（超 64 字、含空白／符號）。成功調帳後，以同鍵重送：(1) 完全相同參數、(2) `reason` 僅多出前後空白／Tab／換行、(3) 換另一位具權限員工帳號送相同參數（且中間已被他人再次調帳改變當前庫存）、(4) 不同 `delta`、(5) 不同 `reason`、(6) 不同 `skuId`。併發測試兩組：(a) **同一把鍵、同一個 SKU、不同 `delta` 或不同 `reason`** 的多連線併發；(b) 40 個併發連線以同一把鍵，其中 20 筆調 SKU-A、20 筆調 SKU-B（SKU-B 原本無庫存列）。最後測因 `INSUFFICIENT_STOCK` 或 `STOCK_LIMIT_EXCEEDED` 遭拒後，先補貨／調降再用原鍵原內容重送。
- **預期**　缺鍵或格式不符回 `400 INVALID_REQUEST`。同鍵同 `skuId`、同 `delta`、同 trim 後 `reason` 重送（含換操作者）一律回第一次的 `200` 與完全相同內容（含首次 `actorId`、當時 `availableBefore`/`availableAfter`、`occurredAt`），不重複異動、不重寫流水與審計。任一比對欄位不同回 `409 IDEMPOTENCY_KEY_CONFLICT`（非 `422`）。同鍵同 SKU 不同內容併發時，**恰好 1 筆生效，其餘皆回 `409 IDEMPOTENCY_KEY_CONFLICT`**。40 併發跨 SKU 結果恰好 1 筆生效、19 筆重送原結果、20 筆 `409`，且落敗 SKU 不留下空的 `0/0` 庫存列。業務 `409`（不足／超限）拒絕不佔用鍵，排除條件後原內容可沿用同鍵成功。
- **可查證據**　各重送回應逐欄比對、兩組併發統計、SKU-B 庫存表列數、被拒後重試成功紀錄。

<a id="inv-qa-14"></a>

### INV-QA-14 調帳輸入邊界（`delta`、`reason`）與 10,000,000 總量硬上限

- **前提與步驟**　`delta` 逐一測試：`0`、`1`、`-1`、`100,000`、`-100,000`、`100,001`、`-100,001`、`1.5`、`"5"`、超過 32 位元整數。`reason` 逐一測試：缺值、空字串、全空白、含控制字元（如 `\u0000`、`\u0007`）、trim 後 4／5／500／501 個 Unicode 字元（含中文與 emoji 非 BMP 字元）。**總量上限起始資料**：因單次調帳最多 100,000（連續調一百次會觸發 5 分鐘 > 20 次告警，直接改 `stock` 則會破壞帳實核對），須以**測試專用 SQL 於同一交易寫入 `stock` 與一筆前後數量相符的 `ADJUST` 流水**建立接近上限之初始狀態（如 `available_qty + reserved_qty = 9,999,998`），再經 API 測調至 `9,999,999`、`10,000,000`（恰好達上限）與 `10,000,001`（超限），並於 DB 層直接測 `chk_stock_total` 對 `INTEGER` 極值相加（轉 `BIGINT`）。
- **預期**　`delta` 僅非零整數且 `|delta| <= 100,000` 通過，其餘一律 `400 INVALID_REQUEST`（附 `details.errors` 欄位錯誤）。`reason` trim 後 5 與 500 個 Unicode 字元通過並存去除前後空白的完整內容，其餘一律 `400` 且**絕不靜默截斷**。總量達 `10,000,000` 成功；達 `10,000,001` 回 `409 STOCK_LIMIT_EXCEEDED`，且 `details.totalQty` 為**調帳前現值**（含 `available + reserved`）、`details.limit` 為 `10,000,000`；極值相加不發生整數溢位、絕不回 `500`。
- **可查證據**　邊界矩陣、起始資料同交易 SQL、HTTP 400／409 JSON、DB `stock` 與 `stock_movement.reason` 實存值。

<a id="inv-qa-15"></a>

### INV-QA-15 取消回補超過總量上限與人工重送（`replay`）流程

- **前提與步驟**　先正常完成 5 件的預留與付款確認（`COMMITTED`），再以**測試專用 SQL 於同一交易將該 SKU 的 `available_qty` 補至 `9,999,998`，並寫入一筆前後數量相符的 `ADJUST` 流水**（避免多次調帳觸發頻率告警或破壞帳實核對）。此時透過 Outbox 投遞 `mercato.inventory.cancel_restock` 指令（預計回補 5 件後達 `10,000,003` 超過上限），同時對另一筆不同 `checkoutId` 投遞正常指令。待事件轉為 `FAILED` 後，由 `OPS_ADMIN` 先執行負向調帳 `-10` 騰出空間，再分別以 `OPS_ADMIN` 與 `SUPER_ADMIN` 呼叫 `POST /api/v1/admin/outbox/{eventId}/replay`（以 Awaitility 等待重送收斂）。
- **預期**　初次 `cancel_restock` 因總量將超 `10,000,000` 而整筆回滾（不部分回補），`cancelRestock` 回 `STOCK_LIMIT_EXCEEDED`，消費者拋 `NonRetryableEventException` 使事件直接轉 `FAILED`（不重試）並觸發告警；僅阻擋該 `checkoutId` 分區後續指令，其他 `checkoutId` 正常處理。調降庫存後，`OPS_ADMIN` 呼叫 `replay` 回 `403 FORBIDDEN`；`SUPER_ADMIN` 呼叫 `replay` 成功，事件收斂後狀態轉 `CANCELLED_RESTOCKED` 且恰好回補 5 件一次。
- **可查證據**　起始資料同交易 SQL、Outbox `FAILED` 紀錄與 `last_error`、另一分區正常發布證據、兩角色 `replay` HTTP 回應、最終庫存與流水。

<a id="inv-qa-16"></a>

### INV-QA-16 SKU 停售／商品下架與既有預留保護（跨模組）

- **前提與步驟**　針對上架中 SKU 建立一筆 `HELD` 預留（15 分鐘 TTL）。在預留進行中，營運於 `catalog` 停售該 SKU（`INACTIVE`）或下架（`INACTIVE`）／封存（`ARCHIVED`）所屬商品。接著分別驗證：(1) 於 15 分鐘內透過 `commit` 完成付款扣減（並可於後續正常履約或走 `cancelRestock` 回補）、(2) 以可注入 `Clock` 推進逾時後透過 `release` 釋放預留。待 `ordering` 結帳 API 就緒後，另驗證對已停售／下架 SKU 發起新結帳。
- **預期**　`catalog` 停售 SKU 或下架／封存商品**不被進行中的 `HELD` 預留阻擋**。既有預留於 15 分鐘內仍可正常 `HELD → COMMITTED`（付款後正常履約，若後續取消亦可 `cancelRestock`），或逾時正常 `HELD → RELEASED` 歸還 `available_qty`。待 `ordering` 補驗：已停售／下架 SKU 無法建立新的結帳預留（由 `ordering` 結帳前回源 `catalog` 拒絕 `409 ITEM_UNAVAILABLE`）。
- **可查證據**　`catalog` 停售／下架回應、既有預留 `commit`/`release`/`cancelRestock` 結果與流水、待補之新結帳 409 回應。

<a id="inv-qa-17"></a>

### INV-QA-17 後台 RBAC 權限隔離與審計白名單交易一致性

- **前提與步驟**　驗證 IAM `V4__add_inventory_stock_read_permission.sql` 可重複執行不失敗。以 6 類身分呼叫全部 4 支後台 API：匿名／無效 Token、買家（`mercato-buyer`）Token、停用／停權員工、僅有 `inventory:stock:read` 之員工、僅有 `inventory:stock:adjust` 之員工、以及 `OPS_ADMIN` 與 `SUPER_ADMIN`。執行成功調帳、重送相同 `Idempotency-Key`、400、404、409，並注入 `AuditLogWriter` 寫入失敗，逐項查驗 `mercato_iam.audit_logs`。
- **預期**　無登入／無效 Token 回 `401 UNAUTHENTICATED`；買家 Token 或缺權限點回 `403 FORBIDDEN`；非 ACTIVE 員工回 `403 ACCOUNT_NOT_ACTIVE`；`OPS_ADMIN` 與 `SUPER_ADMIN` 皆具 `inventory:stock:read` 與 `inventory:stock:adjust`。`AuditFieldFilter` 含 `stock` 白名單（`availableQty`、`reservedQty` 不被剔除）：調帳成功與庫存、流水**同交易**寫入 `STOCK_ADJUST` 審計（含前後數量、`delta`、`adjustmentId`、`movementId`、`actor`、`reason`、`correlationId`）；注入審計失敗時庫存與流水一併回滾。冪等重送成功**不重寫**審計；業務 `404`/`409` 於回滾後獨立交易寫 `DENIED`＋`metadata.code`；`400` 與讀取查詢不寫審計。
- **可查證據**　角色／權限矩陣與 HTTP 結果、審計紀錄 JSON（含前後值）、審計失敗回滾快照。

<a id="inv-qa-18"></a>

### INV-QA-18 模組邊界、事件消費容錯與 RFC 9457 錯誤契約

- **前提與步驟**　執行 `arch-tests/`（ArchUnit＋Spring Modulith）並檢視 migration 與 SQL 計畫。於 Outbox／Inbox 注入 `mercato.inventory.commands.v1` 重複投遞、亂序、消費端處理中斷、4 個 Relay 併發，以及壞訊息（無法解析 JSON、不支援 `schemaVersion`、未知 `eventType`、`partitionKey` 與 `checkoutId` 不符），以 Awaitility 等待收斂。逐項觸發 OpenAPI 4 支端點所有錯誤（含多錯誤同時成立，並單獨測缺必填標頭／壞 JSON 且同時缺權限點之組合），核對 RFC 9457 結構與優先序。
- **預期**　`arch-tests/` 全綠：無跨 Schema JOIN／FK／View、無模組循環依賴（`inventory → catalog/iam`、`ordering → inventory`，`CheckoutOrderLookup` 由 `inventory.api` 定義）。消費端重複／亂序／中斷與 4 Relay 併發最終庫存與 Inbox 紀錄完全正確；壞訊息直接轉 `FAILED`（不重試）；`REJECTED`/`NOT_FOUND` 標為處理完成、寫 `ERROR` 日誌、不擋後續指令。所有 HTTP 錯誤為 `application/problem+json`、附 `code` 與 `correlationId`、`Cache-Control: no-store`，依優先序 **`401 → 403 → 400 → 404 → 409（IDEMPOTENCY_KEY_CONFLICT / INSUFFICIENT_STOCK / STOCK_LIMIT_EXCEEDED）`** 回應；`503` 與 `500` 不排順序，在哪一步故障就在哪一步回應。**例外**：缺少必填標頭或 JSON 無法解析且同時缺權限點時，框架可能先回 `400`，此組合不斷言 `400` 與 `403` 先後，只確認未執行調帳。後台 4 支端點不使用 `OUT_OF_STOCK`、`429`、`422`。
- **可查證據**　CI `arch-tests` 報表、Outbox/Inbox 收斂紀錄、逐錯誤 RFC 9457 回應對照表。

<a id="inv-qa-19"></a>

### INV-QA-19 可觀測性、LGTM 指標與試跑告警驗證

- **前提與步驟**　分為兩階段驗證：
  1. **模組內指標與日誌／Trace（B5 可測）**：於整合環境檢查初始指標註冊；依序觸發一般調帳、單次 `|delta| >= 1,000` 調帳、冪等重送、以可注入 `Clock` 製造逾期 `HELD` 預留（另模擬逾期查詢連 3 次失敗）、遲到 `commit` 命中 `RELEASED`、壞訊息／回補超限轉 `FAILED`、孤兒掃描各結果、等鎖逾時；並於**獨立且用完即丟的資料庫**故意改壞資料觸發帳實核對不符（**不適用共用規則 1「每案結束核對為 0 列」**）。
  2. **LGTM 試跑告警驗證（待 Dennis 建置 Grafana 庫存告警規則後實測）**：於實際執行的服務＋Grafana LGTM 環境，觸發單次 `|delta| >= 1,000`、5 分鐘內逾 20 次調帳、透過測試專用 SQL 於**同一交易一併寫入逾期 `HELD` 預留列、預留明細（`reservation_line`）、`stock.reserved_qty` 與對應 `RESERVE` 流水**（避免只寫預留列而誤觸帳實不符告警），植入期限已超過 300 秒之 `HELD` 預留並以真實時間等待超過 5 分鐘（不適用程式內可注入 `Clock`）、仲裁拒絕、指令失敗，以及於獨立用完即丟資料庫觸發帳實不符告警。驗證「超過 26 小時沒有成功核對」告警時，不必實際等待 26 小時，可於隔離測試環境暫時調低該告警規則門檻，確認告警觸發與恢復後還原規則，並於驗收紀錄記載正式門檻值（26 小時）。於 Prometheus／Mimir、Loki、Tempo 與 Grafana Alerting 檢視全部規則觸發與恢復。
- **預期**　全部指標啟動時以 0 註冊、交易提交後才遞增、重送不計，且**不含**商品／SKU／結帳／操作者高基數標籤：
  - `mercato_inventory_adjustments_total{direction,size}`（達 1,000 為 `large`）
  - `mercato_inventory_overdue_held_reservations` 與 `mercato_inventory_oldest_overdue_held_seconds`（30 秒快取、連 3 次失敗回 NaN、跨實例取 `max`）
  - `mercato_inventory_command_rejected_total{outcome}`、`mercato_outbox_failed_total{topic="mercato.inventory.commands.v1"}`、`mercato_inventory_orphan_scan_total{result}`、`mercato_inventory_lock_timeouts_total{operation}`、`mercato_inventory_reconcile_mismatched_skus`、`mercato_inventory_reconcile_last_success_epoch_seconds`。
  7 條試跑告警（單次 `|delta| >= 1,000`、5 分鐘 > 20 次、最舊逾期 > 300 秒持續 5 分鐘、仲裁拒絕、指令失敗、帳實不符、> 26 小時未核對）正確觸發與恢復；Loki／Tempo 可依 `correlationId`、`traceparent`、`checkoutId`、`skuId` 串聯查得完整事件鏈。
- **可查證據**　LGTM PromQL 指標查詢快照（查 LGTM PromQL，不開 `/actuator/prometheus`）、Grafana 告警歷史／通知紀錄、Loki 與 Tempo 關聯查詢紀錄。

<a id="inv-qa-20"></a>

### INV-QA-20 後續階段驗收（後台 UI、P0b 壓測與 P1／P2 演進）

- **前提與步驟**　待對應階段交付時執行：
  1. **P1 後台管理 SPA（React，依 [ui-spec.md](ui-spec.md) `INV-UI-A01`～`A04`）**：
     - **選商品與查 SKU 庫存（`A01`、`A02`）**：於 `A01` 先選商品（或以 SKU ID 直達 `A03`），於 `A02` 從商品詳情取得 SKU 後一次批次查庫存（無 SKU 時不呼叫庫存 API）；驗證兩段載入各自骨架／「查詢中…」／失敗態，讀取失敗顯示「—」不可顯示為 0。
     - **SKU 詳情與網址商品核對（`A03`）**：確認網址帶 `productId` 且商品詳情含此 `skuId` 才顯示商品名稱與貨號；**網址的商品不含該 SKU**（或無 `productId`／無 `catalog:product:read`／商品查詢失敗）時**只顯示 SKU ID**，庫存與調帳功能照常。流水帳顯示中文類型、前後數量與 `actorId`（`SYSTEM`→系統、`UNKNOWN`→不明（歷史資料）），無編輯／刪除／篩選按鈕。
     - **人工調帳與結果未確認（`A04`）**：入庫／出庫分開且不預選、`|delta| >= 1,000` 二次確認、`reason` 字數與禁填個資／不可修改提醒（純文字輸出不解析 HTML）、表單開啟產生記憶體內 UUID（改方向／數量／原因換新鍵，只改前後空白不換鍵）。驗證 **`500`、`503`、逾時與連線中斷皆進入「結果未確認」畫面並沿用原鍵**（欄位轉唯讀、不自動重送、離開前提示、支援「查看異動紀錄」以 `adjustmentId` 比對）；**結果未確認後按「再送一次」收到 `401`／`403`／`404` 被拒時，維持「結果未確認」並引導查看異動紀錄，絕不可顯示成「沒有調整」**。成功後顯示該次 `availableBefore`→`availableAfter` 並重新讀取目前庫存與流水帳第一頁。
  2. **P0b 壓測**：固定硬體下執行 k6 熱點 1,000 人搶 1 件（不超賣、不崩潰、不拖垮其他商品下單）與結帳 200 RPS 80/20 分佈（p95 < 800 ms）。
  3. **P1／P2 演進**：安全庫存與低庫存自動補貨提醒；多倉（`warehouse_id` 主鍵、鎖序與 10M 上限定義）；賣家（`SELLER_OWNER`/`SELLER_STAFF`/`WAREHOUSE`）依 `seller_id` 隔離調帳（跨賣家 404）；流水帳時間分區表（獨立不分區 `stock_adjustment_key` 保冪等、各分區獨立 `TRUNCATE` Trigger、`DETACH PARTITION` 歸檔與區間核對）。
- **預期**　各項畫面流程、冪等鍵與結果未確認處理、效能、隔離與歸檔不變量均符合該階段驗收門檻，不破壞 P0 防超賣與不可竄改帳本保證。
- **可查證據**　UI 錄影／HAR、k6 壓測報告（含硬體規格）、P2 隔離與分區歸檔實測紀錄。

## 規格差異與依據

1. **狀態與流水命名對照**：[PRD §1.3 補註](prd-srs.md#13-名稱對照與設計差異sasd-補註)已確認資料庫、程式與事件採用 `HELD`、`CANCELLED_RESTOCKED`、`ADJUST`、`CANCEL_RESTOCK`、`REACQUIRE`，對應 PRD 本文之 `RESERVED`、`RESTOCKED`、`MANUAL_ADJUST`、`RESTOCK`。
2. **`INV-FR-004` 取消回補與寬限期**：依 [PRD §1.3](prd-srs.md#13-名稱對照與設計差異sasd-補註) 與 [ADR-0005](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md)，`cancelRestock` 可從任何狀態（`HELD`、`COMMITTED`、`RELEASED`、無紀錄）進入終態 `CANCELLED_RESTOCKED`；寬限期 30 分鐘內可用 `reacquire` 從 `RELEASED` 重新扣回並直轉 `COMMITTED`。INV-QA-05／06 依此驗證，不以「僅限 `COMMITTED` 才能回補」作為預期。
3. **逾時判定歸屬與孤兒掃描**：15 分鐘逾時由 `ordering` 判定，`inventory` 不自行計時釋放；超過 45 分鐘且超期限 30 分鐘之孤兒預留由 `inventory` 掃描並經 `CheckoutOrderLookup` 向 `ordering` 查證（INV-QA-06／07）。
4. **PostgreSQL Append-only Trigger 實作**：PostgreSQL 不支援單一 row trigger 涵蓋 `TRUNCATE`（`0A000`），故拆為 row trigger（`BEFORE UPDATE OR DELETE`）與 statement trigger（`BEFORE TRUNCATE`），並由 INV-QA-10／11 驗證兩者皆啟用。
5. **不對買家揭露可售數量與冪等衝突碼**：結帳 `409 OUT_OF_STOCK` 僅列 `skuId` 與 `requestedQty`（不回可售數量）；後台調帳同鍵不同內容採 `409 IDEMPOTENCY_KEY_CONFLICT`，與結帳使用同一個代碼，已登記於 [mercato.md §六](../mercato.md) 與 [設計 §八](../design/inventory.md#八錯誤碼)。
