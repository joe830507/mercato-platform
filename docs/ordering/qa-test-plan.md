# 結帳與訂單（Ordering）驗收測試計畫

> **目前狀態：規劃中／尚未實測。**
> 本計畫基準為遠端 `main` 的 `a8aed53`（含 PRD v1.1、設計文件 `docs/design/ordering.md`、ADR-0016 與 ADR-0005；後端 OpenAPI `docs/api/ordering-openapi.yaml`、四份事件 JSON Schema 與程式碼 OR1～OR9 尚未交付）。需求對應與待驗範圍見[需求追蹤矩陣](qa-rtm.md)。設計文件中於拋棄式 PostgreSQL 18.7 容器執行之 SQL 實測僅供架構驗證參考，不能代替後端 OR1～OR9 交付版與跨模組整合之正式驗收實測。

## 執行與紀錄

| 階段 | 環境與資料 | 執行與門檻 |
| --- | --- | --- |
| 文件核對 | 對照 [PRD §一～四、七](prd-srs.md)（v1.1）、[設計 §一～十八](../design/ordering.md)、[ADR-0016](../adr/ADR-0016-checkout-lease-and-single-payment-decision.md)、[ADR-0005](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md)、[ADR-0004](../adr/ADR-0004-transactional-outbox-and-event-publisher-abstraction.md)、[ADR-0001](../adr/ADR-0001-naming-schema-per-module-and-boundary-enforcement.md)、[ADR-0012](../adr/ADR-0012-jooq-data-access.md)、[mercato.md §六、七、十、十一](../mercato.md)、[P0a 測試計畫](../p0a-test-plan.md) | 核對 10 條 FR（`ORD-FR-001`～`010`）、5 條 NFR（`ORD-NFR-001`～`005`）及其子條件，確認每個案例可回查來源；待 OR1（`docs/api/ordering-openapi.yaml` 與四份 JSON Schema）定稿後複核欄位與錯誤範例。 |
| P0a 模組與 DB 整合（OR1～OR7） | 隔離的 PostgreSQL 18.7（Testcontainers）、正式 Flyway（`V1`＋`V2__create_checkout_and_order_tables.sql`、IAM `V5`）、Redis（限流與故障注入）、候選版 `ordering`／`iam`／`catalog`／`inventory`（含 B3 `reserve`）模組、Outbox／Inbox 與多實例 Relay、兩條以上獨立 DB 連線、可注入 `Clock`、不同權限與狀態測試帳號（買家、停權買家、`OPS_ADMIN`、`SUPER_ADMIN`、單一權限點員工）。 | 執行 ORD-QA-01～16 及 ORD-QA-17（模組內指標與日誌／Trace）之當期範圍；單靠 mock 無法驗收租約 `lease_token`、行級 CAS、唯一約束、Trigger、`lock_timeout`/`statement_timeout` 與同交易 Outbox。硬性預期逐項符合，失敗附缺陷與重驗證據。 |
| P0a 跨模組端到端（待 `cart` CT4、`inventory` B6、`payment` 模組六） | 接入正式購物車消費者（CT4）、庫存孤兒掃描（B6＋OR8 `CheckoutOrderLookup`）與模組六 `payment`（退款指令消費者、`mercato.payment.succeeded`／`refund_completed` 雙邊契約與真實金流逾時／退款重試）。 | 補驗 ORD-QA-06、07、08、09、13 中須跨模組端到端串接之子條件（真實登入→結帳→購物車扣減、`customerId == Token sub`、情境 5／11／12／R1／R2、情境 B 孤兒掃描完整收斂、四份 JSON Schema 雙邊驗證）。 |
| P0a 整體驗收與 P0b 壓測／告警（OR9） | CI 連續 20 輪自動化回歸（16 項失敗情境＋R1／R2）、固定硬體規格 k6 壓測環境、PostgreSQL＋Redis＋Grafana LGTM 全套觀測堆疊（含 Dennis 建置之訂單 9 條試跑告警規則）。 | 補驗 ORD-QA-17 的 CI 20 連過、1,000 併發熱點搶購與 200 RPS 基準、以及 9 條 LGTM 試跑告警觸發／恢復。 |
| P1／P2 前端與演進 | 買家前台（Nuxt）結帳／訂單追蹤頁、後台（React）訂單管理 SPA、運費／優惠券、地址簿、物流 Webhook、更正單號、帳號註銷檢查、以及 P2 多賣家拆單／退換貨部分退款／多幣別／拆服務。 | 於對應階段交付時驗收 ORD-QA-17 之 P1／P2 項目。 |

### 共用不變量、時間控制與紀錄紀律

1. **強制不變量與核心守則**：每個整合測試案例收斂後，須自動檢核 [P0a 測試計畫](../p0a-test-plan.md) 不變量 **I1～I10** 與[設計 §1.3](../design/ordering.md#13-必守規則)：
   - **I1～I3 與「有訂單就一定有庫存」**：庫存兩句帳實核對結果為 0 列，且每張有效訂單皆對應合法庫存預留（無孤兒 `HELD` 遺留）。
   - **I4～I5**：每個 `checkout_id` 最多一筆 `SETTLED` 付款決策；每筆 `REFUND` 決策恰好對應一筆 `mercato.payment.request_refund` 指令；實收金額等於有效訂單加應退金額。
   - **I6、I10**：`order_status_history` 之 `order_version` 自 1 連續無缺口、`from_status` 與前筆 `to_status` 相接、末筆等於 `orders.status`，無轉換表外之流轉。
   - **I7**：收斂後無卡住之 `PENDING`/`FAILED` Outbox 事件（刻意注入壞訊息之測試除外），重送不改變最終結果。
   - **I8～I9**：每個 `(buyer_id, idempotency_key)` 最多一張訂單；`total_amount_minor = subtotal_minor + shipping_fee_minor - discount_amount_minor`（P0 `shipping_fee_minor = 0`、`discount_amount_minor = 0`），且台幣金額必為 `100` 之倍數。
   - **零明文 PII**：收件資訊僅存在 `order_recipients`；事件、日誌、審計、`payment_decisions` 與 `checkout_requests.result_body` 皆不得含收件人明文手機或地址。
2. **測試步驟與資料完全獨立**：每個案例、每個子步驟與每個矩陣分格皆必須使用**各自獨立的新買家帳號、獨立新 SKU 與獨立初始訂單**（或明確還原回獨立初始狀態後再執行），絕不讓前一步的狀態變更或庫存耗盡汙染後一步的預期結果。
3. **併發斷言原則**：所有併發競態案例（搶最後 1 件、同鍵併發、付款撞逾時、取消撞出貨、確認收貨撞自動完成）僅斷言不變量、合法最終狀態與單一勝出，不綁定哪一方必須勝出。
4. **時間控制與條件等待**：程式內的整合測試（15 分鐘付款期限、30 秒租約、2 分鐘工作階段沿用門檻、30 分鐘寬限期與 +1 ms 邊界、7 天自動完成與 ±1 ms 邊界、45 分鐘孤兒掃描等）**一律使用可注入的 `Clock`** 推進時間，非同步事件收斂使用 **Awaitility** 條件等待，**嚴禁使用 `Thread.sleep`** 避免偶發失敗。**適用例外**：結帳同鍵等待（5 秒）使用真實時間不受 `Clock` 影響；接 Grafana LGTM 之告警驗證（ORD-QA-17）為實際執行的服務，其「持續 5 分鐘」等時間窗條件依真實時間計算，不適用程式內可注入 `Clock`，改以過期測試資料搭配真實等待驗證。
5. **錯誤優先序、路徑參數邊界與紀錄紀律**：
   - 所有 HTTP 錯誤共用 ORD-QA-15 的 RFC 9457 與優先序 **`401 → 403 → 400 → 404 → 409`**（`503`/`500` 不排順序，在哪一步故障就在哪一步回應；缺必填標頭／壞 JSON 同時缺權限點時不斷言 `400` 與 `403` 先後，只確認未異動任何資料）。
   - **路徑參數非法值邊界**：測試 `{orderId}` 等路徑參數之非法值時，僅使用**能到達端點**的值（如含點號 `ord.bad`、URL 編碼空白 `ord%20bad`、65 字元字串），**不可把空字串或未編碼斜線 `/` 放進路徑參數測試**（空字串與 `/` 僅於 Request Body 欄位測試）。
   - 每次實測記錄案例 ID、commit SHA、環境版本、測試資料識別、操作者、UTC 時間、步驟、實際值、證據位置與通過／失敗／受阻判定，並以同一 `correlationId` 串聯 HTTP、DB、事件信封、審計與 LGTM 日誌／Trace。

### 訂單狀態機與核心流轉圖

對齊 [設計 §3.1](../design/ordering.md#31-狀態圖) 與 [PRD §5.2](prd-srs.md#52-state-diagram訂單完整狀態機含-30-分鐘寬限期恢復路徑)：

```mermaid
stateDiagram-v2
    [*] --> PENDING_PAYMENT : 結帳建單（payment_deadline_at = created_at + 15m）
    PENDING_PAYMENT --> PAID : 付款裁決成立（同交易發 commit_reservation）
    PENDING_PAYMENT --> EXPIRED : 逾時掃描或過晚付款（同交易發 release_reservation）
    PENDING_PAYMENT --> CANCELLED : 買家取消（必填原因，同交易發 release_reservation）
    EXPIRED --> PAID : 30m 寬限期內且 reacquire 成功（單一交易）
    PAID --> PREPARING : 後台接單（order:ship）
    PAID --> CANCELLING : 買家或後台取消（必填原因，發 cancel_restock 與 request_refund）
    PREPARING --> SHIPPED : 後台出貨（order:ship，必填物流商與單號）
    PREPARING --> CANCELLING : 買家或後台取消（與出貨 CAS 仲裁）
    CANCELLING --> CANCELLED : 有效付款退款完成（refund_completed）
    SHIPPED --> DELIVERED : 後台標記送達（order:ship）
    DELIVERED --> COMPLETED : 買家確認收貨或送達滿 7 天自動完成
    CANCELLED --> [*]
    COMPLETED --> [*]
```

## 驗收案例

下列 409 名稱均指回應的業務 `code`；所有 HTTP 錯誤共用 ORD-QA-15 的 RFC 9457 與優先序檢查。

<a id="ord-qa-01"></a>

### ORD-QA-01 結帳成功、明細與收件快照不可變、對外單號與 P0 金額規則

- **前提與步驟**　建立獨立買家帳號與 2 個同賣家上架且有庫存之 SKU。
  1. **正常結帳與回應契約**：以可注入 `Clock` 設定時間於 UTC 與台北跨日交界（例如 `2027-01-01T16:00:00Z`，即台北 `2027-01-02 00:00:00`），呼叫 `POST /api/v1/checkouts`（帶合法 `Idempotency-Key`、2 項商品與 `expectedPriceMinor`、台灣收件資訊）。
  2. **快照不可變性**：建單成功後，於 `catalog` 依序修改商品名稱、規格名稱、調整單價、停售其中一個 SKU、並將另一個商品下架／封存，再次查詢該筆訂單詳情與明細資料表。
  3. **對外單號撞號處理**：以測試替身控制單號產生器，於獨立結帳分別模擬：(a) 連撞 2 次既有 `order_no` 後第 3 次產生新單號；(b) 連撞 5 次既有 `order_no`；(c) 兩條連線同時使用同一個單號寫入。
  4. **P0 單一賣家異常防線**：於獨立測試準備兩個不同 `seller_id` 的上架 SKU 一起送結帳。
- **預期**　(1) 回傳 `201 Created`（帶 `Cache-Control: no-store`、`X-Correlation-Id`），包含 `checkoutId`（`chk_`）、`orderId`（`ord_`）、`orderNo`（符合 `^ORD-[0-9]{8}-[2-9A-HJKMNP-TV-Z]{6}$`，不含 `0 O 1 I L U`，日期段為台北日期 `20270102`）、`currency: "TWD"`、`subtotalMinor`、`shippingFeeMinor: 0`、`discountAmountMinor: 0`、`totalAmountMinor`（等於 `subtotalMinor` 且為 `100` 之倍數）、`createdAt`、`paymentDeadlineAt`（精準等於 `createdAt + 15m`）；201 回應與 `checkout_requests.result_body` **不含** `status` 與收件資訊。`order_status_history` 寫入第 1 筆（`order_version = 1`、`from_status = null`、`to_status = PENDING_PAYMENT`）。(2) `catalog` 異動後，既有訂單之品名、規格、成交單價、小計、總額與收件快照完全不變。(3) 連撞 2 次時透過 `INSERT ... ON CONFLICT (order_no) DO NOTHING` 第 3 次成功且交易不中止；連撞 5 次時交易回滾、執行補償釋放庫存並回 `500 INTERNAL_ERROR`；併發同單號由後到者自動重產成功。(4) 跨賣家品項回 `500 INTERNAL_ERROR` 並寫 `ERROR` 日誌，無訂單與預留殘留。
- **可查證據**　201 HTTP 回應與標頭快照、台北跨日 `orderNo` 紀錄、`catalog` 異動前後詳情比對、撞號重試與 5 次失敗補償紀錄、跨賣家 500 與日誌。

<a id="ord-qa-02"></a>

### ORD-QA-02 結帳輸入驗證、台灣手機正規化、雙上限（50 SKU／99 件）與共用設定

- **前提與步驟**　以下每一子項皆使用獨立請求驗證：
  1. **`Idempotency-Key` 標頭**：缺漏、空字串、65 字元、含空白或非法符號。
  2. **商品清單（Request Body）**：`items` 空陣列、重複 `skuId`、50 種 SKU（邊界通過）與 51 種 SKU（超限）；`skuId` 於 Request Body 測空字串、含空白、含斜線 `/`、65 字元；`quantity` 測 `0`、`-1`、`1`、`99`、`100`、`1.0`、`1e0`、`"1"`、`true`、`null`；`expectedPriceMinor` 測缺漏、`0`、`-100`、`100.5`、`"100"`；於 Body 額外夾帶 `buyerId`、`totalAmountMinor`、`expectedPriceVersion`。
  3. **收件資訊**：`recipient.name` 測缺值、空字串、全空白、含控制字元（如 `\u0000`）、trim 後 1／50／51 個 Unicode 字元（含中文與 emoji）；`recipient.phone` 測全形數字、含空白／連字號（如 `0912-345-678`）、`+886 912 345 678`（皆應正規化為 `0912345678` 並通過）以及市話、國外號碼、9 碼／11 碼、`08` 開頭（皆拒絕）；`recipient.address` 測含控制字元、trim 後 4／5／200／201 字元。
  4. **共用上限設定**：檢查 `mercato.purchase-limits.max-distinct-skus`（範圍 `1..100`）與 `max-qty-per-sku`（範圍 `1..999`）缺漏或越界時應用啟動失敗；透過 `app` 整合測試確認 `cart`、`ordering`、`inventory` 三模組讀到完全相同的設定值。
- **預期**　所有非法輸入一律回 `400 INVALID_REQUEST`，**不寫 `ERROR` 日誌、不綁定冪等鍵、不預留庫存、不截斷字串**；錯誤回應僅列欄位名稱與原因，**絕不回顯輸入值**（防個資外洩）。P0 結帳僅收並檢核 `expectedPriceMinor`；多餘欄位（含 `expectedPriceVersion`、`buyerId`、`totalAmountMinor`）被忽略不影響結果。合法台灣手機一律以正規化後之 `09XXXXXXXX` 存入 `order_recipients.phone`。設定缺漏或越界時啟動失敗，三模組上限值完全一致。
- **可查證據**　輸入邊界矩陣、HTTP 400 `details`（無回顯值檢核）、DB 正規化手機實存值、啟動失敗與三模組設定一致測試報表。

<a id="ord-qa-03"></a>

### ORD-QA-03 結帳嚴格檢查順序（不可售 → 變價 → 缺貨）、絕不預留與全有或全無預留（對應情境 3、4）

- **前提與步驟**　以下每一子項皆以獨立買家、獨立 `Idempotency-Key` 與獨立 SKU 執行，並於前後比對 `mercato_inventory` 庫存、預留與流水表：
  1. **不可售（`ITEM_UNAVAILABLE`）**：單獨測草稿商品（`DRAFT`）、下架商品（`INACTIVE`）、封存商品（`ARCHIVED`）、停售 SKU（`INACTIVE`）、不存在 SKU；另測同一請求內「同時含 2 個不可售 SKU ＋ 1 個變價 SKU ＋ 1 個缺貨 SKU」。
  2. **價格變動（`PRICE_CHANGED`）**：單獨測漲價、降價、改價後改回原價（不應報變價）；另測同一請求內「全部可售，但同時含 2 個變價 SKU ＋ 1 個缺貨 SKU」。
  3. **庫存預留（`OUT_OF_STOCK`）**：全部可售且價格一致，但 5 個 SKU 中有 2 個缺貨（含無庫存列 SKU）；驗證呼叫 `inventory.api.reserve` 時外層無 `ordering` 資料庫交易。
  4. **固定結果重送與缺貨後補貨防線**：將 (1)(2)(3) 之原鍵原內容重送（即使事後已上架／改回原價／補貨）；另驗證 (3) 缺貨定案後，`inventory` 已留下關閉之 `RELEASED` 紀錄，若有延遲的舊執行者於補貨後仍對舊 `checkout_id` 呼叫 `reserve` 會遭拒。最後改換新 `Idempotency-Key` 並更新價格／補貨後重送結帳。
- **預期**　檢查嚴格遵守「不可售 → 變價 → 缺貨」，每次只回報當前階段錯誤且列出該階段**全部異常品項（依 `skuId` 昇冪排序）**：
  - (1) 回 `409 ITEM_UNAVAILABLE`（`details.items: [{ skuId }]`），**零庫存預留**、零訂單。
  - (2) 漲／降價回 `409 PRICE_CHANGED`（`details.items: [{ skuId, expectedPriceMinor, currentPriceMinor, currency }]`），**零庫存預留**、零訂單；改回原價正常通過。
  - (3) 回 `409 OUT_OF_STOCK`（`details.items: [{ skuId, requestedQty }]`，**絕不揭露可售剩餘數量**），整筆回滾零部分預留，且作廢交易同交易呼叫 `inventory.release` 寫入空 `RELEASED` 紀錄（補貨後舊 `checkout_id` 再預留回 `CHECKOUT_CLOSED`）。
  - (4) 上述三種 `409` 與 `201` 均保存為固定結果，同鍵重送一律回相同固定結果（僅 `correlationId` 不同）；換用新鍵後正常建立訂單。
- **可查證據**　三階段與複合異常 HTTP 409 JSON、庫存零預留快照、缺貨後 `RELEASED` 關閉紀錄與重送驗證。

<a id="ord-qa-04"></a>

### ORD-QA-04 結帳冪等鍵、併發重送等待、熱點搶購與限流 Redis Fail-Open（對應情境 1、2）

- **前提與步驟**　透過真實連接埠與併發屏障（barrier），各項使用獨立買家與獨立 SKU：
  1. **同鍵併發 20 連線 × 20 輪（情境 2）**：**每輪換用獨立新買家**（避免同一買家 1 分鐘內第 11 把鍵觸發 `429`），由當輪買家以同一 `Idempotency-Key` 同時送出 20 筆結帳（涵蓋品項順序不同、JSON 空白不同、手機寫法不同如 `0912-345-678` 與 `+886 912 345 678`）。
  2. **同鍵不同內容與跨買家同鍵**：同買家於 `PROCESSING` 與 `COMPLETED` 兩狀態下分別以同鍵送出不同品項／數量／預期價／收件人；另由買家乙使用與買家甲相同的 `Idempotency-Key` 結帳。
  3. **處理中等待不占連線池**：將 DB 連線池設為 `2`，讓第 1 個請求暫停於處理中，同時由同買家送出 20 個同鍵重送請求等待；期間由另一位買家丙發起結帳。再測單一等待超過 5 秒（真實時間，不受 `Clock` 影響）以及超過單實例 50 個等待者上限。
  4. **限流與 Redis Fail-Open**：同買家 60 秒內以 10 把不同 `Idempotency-Key` 結帳後送第 11 把（並重送第 11 把與重送已完成之第 1 把）；另分別模擬 Redis 拒絕連線、無回應與延遲 200 ms（超過 100 ms 上限）時發起結帳。
  5. **熱點搶購（情境 1）**：40 位獨立買家同時搶購最後 1 件 SKU（P0b 階段再關閉限流補測 1,000 併發）。
- **預期**　(1) 每輪 20 個回應皆為完全相同的 `201`（僅 `correlationId` 不同），僅有 1 筆請求、1 張訂單、1 次預留，**零 `429`**。(2) 同鍵不同內容一律回 `409 IDEMPOTENCY_KEY_CONFLICT`；跨買家同鍵互不影響各自成功。(3) 20 個等待者每 200 ms 短查詢即還連線，買家丙照常結帳成功不被卡死；等逾 5 秒或超過 50 等待者回 `409 CHECKOUT_IN_PROGRESS`（附 `Retry-After`）。(4) 第 11 把新鍵回 `429 RATE_LIMITED`（附 `Retry-After`），該鍵不加入集合亦不綁定內容、時間窗內重送仍 `429`，但重送已存在的第 1 把鍵不受限流影響；Redis 故障或逾 100 ms 一律 Fail-Open 放行並遞增 `mercato_ordering_rate_limit_bypassed_total`。(5) 40 搶 1 恰好 1 筆 `201`、39 筆 `409 OUT_OF_STOCK`，零超賣、零 `5xx`。
- **可查證據**　20 輪併發報表、連線池=2 期間買家丙成功紀錄、限流與 Redis 故障放行指標、40 搶 1 最終庫存與訂單快照。

<a id="ord-qa-05"></a>

### ORD-QA-05 結帳 6 大中斷點、30 秒租約接手（2 分鐘門檻）、舊執行者隔離與補償（對應 K8、ADR-0016）

- **前提與步驟**　針對[設計 §4.3](../design/ordering.md#43-每個中斷點的結果) 全部 6 個中斷點與[§4.4](../design/ordering.md#44-接手與補償) 接手／補償路徑，**每個子情境皆使用獨立買家、獨立 `Idempotency-Key` 與獨立 SKU**，並以可注入 `Clock` 精準控制 30 秒租約與 2 分鐘門檻：
  1. **租約未到期保護與 6 個中斷點逐一驗證**：
     - (0) **租約到期前（30 秒內）不可接手**：原請求停在處理中且租約尚未到期（`Clock` 推進 < 30s），同鍵重送請求嘗試處理，驗證不發生接手且等待逾 5 秒回 `409 CHECKOUT_IN_PROGRESS`。
     - (1) 綁定鍵後中斷（無工作階段）→ `Clock` 推進 > 30s 後同鍵重送。
     - (2) 建立 `OPEN` 工作階段後、預留前中斷 → 分別於建立後 < 2m（含期間改價）與 ≥ 2m 同鍵重送。
     - (3) 預留成功（`HELD`）後、建單前中斷 → 分別於 < 2m（`reserve` 回 `ALREADY_RESERVED`）與 ≥ 2m（作廢釋放換新 `checkout_id`）同鍵重送；另有買家不再重送組，驗證孤兒掃描兜底。
     - (4) 建單交易提交前回滾 → 驗證同 (3)。
     - (5) 建單提交後、回應前斷線 → 驗證立即回保存之 `201`（不必等租約），且原連線斷線補償流程先鎖請求列看到已建單，**絕不誤釋放庫存**。
     - (6) 補償途中中斷 → 驗證「標記 `VOIDED` ＋ `inventory.release`（savepoint）」同交易原子性（全成功或全未做）。
  2. **舊執行者失去租約隔離（`lease_token` 防護）**：以 barrier 將原執行者 A 分別暫停於「預留前」、「預留後」、「建單前」與「補償前」4 個位置；推進 `Clock` > 30s 後由重送請求 B 換新 `lease_token` 接手並完成建單（或建單前）；再放行舊執行者 A 繼續執行建單或補償釋放。另測「舊執行者正在建單持鎖時」B 嘗試接手。
  3. **建單超期與 `reserve` 異常**：工作階段建立後推進 `Clock` 至 `payment_deadline_at` 才執行建單；另注入 `reserve` 拋例外／逾時、`CHECKOUT_CLOSED`（仍持租約 vs 已失租約）與 `LINES_MISMATCH`。
- **預期**　(1) 租約未到期（< 30s）時同鍵重送不接手、等待逾時回 `409 CHECKOUT_IN_PROGRESS`；6 個中斷點結果與[設計 §4.3](../design/ordering.md#43-每個中斷點的結果) 逐格一致：未滿 2 分鐘接手沿用原 `checkout_id`、快照價格與期限（遞增 `takeovers{action="resumed"}`）；滿 2 分鐘作廢舊工作階段並同交易釋放、改用新 `checkout_id` 重新檢查（遞增 `takeovers{action="restarted"}`）。(2) 舊執行者 A 在 4 個位置恢復後皆因 `lease_token` 不符被拒，**絕不可建立第二張訂單，亦絕不可釋放接手者 B 的庫存**，轉為等待並取得與 B 相同的最終回應；舊執行者正在建單時 B 等鎖後直接取得已保存 `201`。(3) 到達 `payment_deadline_at` 時建單被擋下（無訂單）；`reserve` 例外／逾時走作廢釋放、立即放掉租約並回 `503`（可立即以同鍵重試）；`CHECKOUT_CLOSED` 分支下，**租約仍是自己的**時作廢舊工作階段後換新 `checkout_id` 且**只重試一次**，**已失去租約**時改為等待並取得接手者的結果；`LINES_MISMATCH` 作廢、記 `ERROR` 回 `500`。全程嚴格成立「有訂單就一定有庫存」。
- **可查證據**　6 中斷點 × 30s/2m 矩陣、4 位置舊執行者攔截紀錄、提交斷線回 201 紀錄、補償與接手指標快照。

<a id="ord-qa-06"></a>

### ORD-QA-06 15 分鐘固定付款期限、失敗換卡不延時、`findCheckoutForPayment` 與逾時掃描（對應情境 5、R1、R2）

- **前提與步驟**　使用可注入 `Clock` 與獨立訂單：
  1. **`ordering.api.findCheckoutForPayment(checkoutId)` 契約**：分別於「無訂單」、「`PENDING_PAYMENT` 未過期」、「`PENDING_PAYMENT` 剛好等於期限（`now == payment_deadline_at`）」、「`PENDING_PAYMENT` 已過期（`now > payment_deadline_at`）」、「`EXPIRED`」、「`PAID`/`PREPARING`/`SHIPPED`/`DELIVERED`/`COMPLETED`」、「`CANCELLING`/`CANCELLED`」狀態呼叫，檢核回傳欄位與 `PaymentEligibility`。
  2. **付款失敗與重試不延時（R1、R2，跨模組部分待模組六補驗）**：對 `PENDING_PAYMENT` 訂單投遞付款失敗事件（`mercato.payment.events.v1` 其他類型）；推進 `Clock` 至期限前再投遞成功事件；另準備一筆已 `PAID` 訂單收到遲到失敗事件；以及超過 `payment_deadline_at` 後檢核 `findCheckoutForPayment` 狀態。
  3. **逾時掃描排程**：準備 105 筆 `PENDING_PAYMENT` 訂單，使用 `Clock` 測 `payment_deadline_at - 1ms`（未到期）與 `payment_deadline_at`（剛好到期）；鎖定其中 1 筆訂單列驗證 `SKIP LOCKED`；注入第 1 批中單筆失敗驗證以 `(payment_deadline_at, order_id)` 翻頁後第 101～105 筆仍正常處理；最後啟動雙實例同時掃描同一批到期訂單。
- **預期**　(1) `findCheckoutForPayment` 依序回 `Optional.empty()`、`PAYABLE`、`PAYABLE`（剛好等於期限仍可付款）、`DEADLINE_PASSED`、`DEADLINE_PASSED`、`ALREADY_PAID`、`CLOSED`，且不含收件資訊與品項。(2) 付款失敗事件安全略過（不寫 `FAILED`），訂單維持 `PENDING_PAYMENT`、庫存維持 `HELD`、`payment_deadline_at` 永不變更；於期限內換卡重試投遞成功事件後，訂單正常轉為 **`PAID`**（寫入 `settled_payment_id` 與 `commit_reservation`）；遲到失敗事件不倒退已 `PAID` 訂單；過期後 `findCheckoutForPayment` 回 `DEADLINE_PASSED`。(3) `deadline - 1ms` 不轉 `EXPIRED`；到期後逐筆於獨立本地交易 CAS 轉 `EXPIRED`、寫 `order_status_history`（`trigger_code = PAYMENT_TIMEOUT`、`actor_type = SYSTEM`、`actor_id = null`）與同交易 Outbox `mercato.inventory.release_reservation`（`idempotencyKey = "{orderId}:v{version}:release"`）；遇鎖直接略過、單筆失敗寫 `WARN` 不擋後續翻頁、多實例併發只生效一次且零重複釋放。
- **可查證據**　`findCheckoutForPayment` 狀態表、±1 ms `Clock` 掃描紀錄、`SKIP LOCKED` 與 105 筆翻頁結果、Outbox 與歷程快照。

<a id="ord-qa-07"></a>

### ORD-QA-07 付款確認裁決表、防雙重付款（`settled_payment_id`）與每筆 `paymentId` 只裁決一次（對應情境 6、13）

- **前提與步驟**　透過 `mercato.payment.events.v1`（`mercato.payment.succeeded`，`schemaVersion = 1`，consumer group `ordering`）投遞付款成功事件，**每一子項使用獨立初始訂單與結帳工作階段**：
  1. **裁決表 #0（同一 `paymentId` 不同 `eventId` 重複到達，情境 6）**：
     - (a) 兩筆相同 `paymentId`、不同 `eventId` 之事件併發到達（50 輪）。
     - (b) 訂單已 `EXPIRED` 且缺貨，第一筆事件（`eventId = E1`）對 `paymentId = P1` 裁決 `REFUND`（`OUT_OF_STOCK`）並寫出退款指令；接著對該 SKU 補貨，再投遞 `paymentId = P1`、`eventId = E2` 的第二筆事件；最後再於寬限期內投遞**另一筆不同 `paymentId = P2`** 之成功事件。
  2. **裁決表 #1（雙重付款，情境 13）**：對同一 `checkoutId` 同時投遞兩筆不同 `paymentId`（`P1`、`P2`）之成功事件，重複 50 輪。
  3. **取消中／已取消訂單收到付款事件（各自獨立初始資料，依序命中裁決表 #0、#1、#2）**：
     - (a) `CANCELLING` 訂單（已有有效付款 `P1`）收到**同一個 `paymentId`（`P1`）**之事件；
     - (b) `CANCELLING` 訂單（已有有效付款 `P1`）收到**另一個 `paymentId`（`P2`）**之事件；
     - (c) **已付款後取消、退款完成之 `CANCELLED` 訂單**（已有有效付款 `P1`），分別以獨立訂單測收到同一個 `paymentId`（`P1`）與另一個 `paymentId`（`P2`）；
     - (d) **待付款時買家直接取消之 `CANCELLED` 訂單**（無有效付款），分別測寬限期內與過寬限期收到付款成功事件。
  4. **裁決表 #3、#4（逾 30 分鐘寬限期）**：`first_confirmed_at > payment_deadline_at + 30m`，分別對仍為 `PENDING_PAYMENT` 與已為 `EXPIRED` 之訂單投遞。
  5. **裁決表 #5（及時且待付款）**：`first_confirmed_at <= payment_deadline_at + 30m` 且訂單 `PENDING_PAYMENT`。
  6. **不可裁決壞訊息**：分別投遞查無 `checkoutId`/訂單、金額或幣別與訂單不符、同一 `paymentId` 曾屬他筆結帳、不支援之 `schemaVersion`（如 `2`）或壞 JSON。
- **預期**　(1)(a) 50 輪每輪恰好 1 次裁決、另一事件略過；(b) 補貨後 `P1` 的第二個事件看到既有 `payment_decisions` 紀錄直接略過、**絕不翻轉為 `PAID`**，退款指令維持僅 1 筆；因被拒付款**不占用 `settled_payment_id`**，後續寬限期內的 `P2` 可成功裁決 `SETTLED` 並轉 `PAID`。(2) 50 輪每輪恰好 1 筆寫入 `settled_payment_id`（`SETTLED`）並轉 `PAID`，另一筆裁決 `REFUND`（`DUPLICATE_PAYMENT`）並寫出 `mercato.payment.request_refund`。(3) 裁決表依序檢查：(a) `CANCELLING` 收到同 `paymentId` 走 **#0 略過**，不新增裁決與退款指令；(b) `CANCELLING` 收到另一 `paymentId` 走 **#1**，維持 `CANCELLING`、裁決 `REFUND`（`DUPLICATE_PAYMENT`）並寫出退款指令；(c) 已付款後取消完成之 `CANCELLED` 同上（同 `paymentId` 走 **#0 略過**，另一 `paymentId` 走 **#1 `DUPLICATE_PAYMENT`**）；(d) 待付款直接取消之 `CANCELLED` 走 **#2**，維持 `CANCELLED`、裁決 `REFUND`（`ORDER_CANCELLED`）並寫出退款指令。(4) `PENDING_PAYMENT` 轉 `EXPIRED`（`LATE_PAYMENT`）並同交易寫出 `release_reservation`＋`request_refund`（`LATE_PAYMENT`）；已 `EXPIRED` 維持不變並寫出 `request_refund`。(5) 轉 `PAID`（`PAYMENT_CONFIRMED`、`paid_at = first_confirmed_at`）、鎖定 `settled_payment_id` 並寫出 `commit_reservation`。(6) 一律拋 `NonRetryableEventException` 轉 `FAILED` 並告警，**不寫 `payment_decisions`、不改訂單**。
- **可查證據**　裁決表 #0～#5 逐格 DB 與 Outbox 快照、50 輪雙重付款與同 `paymentId` 併發統計、補貨後 `P1` 不翻盤與 `P2` 成立紀錄、壞訊息 `FAILED` 紀錄。

<a id="ord-qa-08"></a>

### ORD-QA-08 付款撞逾時 CAS 仲裁、30 分鐘寬限期邊界、`reacquire` 恢復與恢復途中當機（對應情境 7、8、9、C）

- **前提與步驟**　使用可注入 `Clock` 與獨立訂單：
  1. **付款撞逾時（情境 8）**：以 barrier 強制「逾時先完成」與「付款先完成」兩種先後順序，並跑 200 輪（100 輪逾時先、100 輪付款先）。
  2. **30 分鐘寬限期精確邊界（情境 7）**：以不可變 `first_confirmed_at` 分別對「已 `EXPIRED`」與「仍 `PENDING_PAYMENT`」兩組訂單測試三個時間點：(a) 剛好 `payment_deadline_at`、(b) `payment_deadline_at + 30m`、(c) `payment_deadline_at + 30m + 1ms`（另將事件到達當下的 `Clock` 推晚，確認判定依據為 `first_confirmed_at` 而非收件時間）。
  3. **寬限期內 `EXPIRED` 之 `reacquire` 四分支（裁決表 #6、#7、#8）**：各自獨立初始資料，於 `EXPIRED` 狀態下投遞及時付款事件：
     - (a) 原預留仍為 `HELD`（`release_reservation` 尚未到達庫存），成功後再投遞遲到的 `release_reservation`；
     - (b) 原預留已 `RELEASED` 且庫存足夠；
     - (c) 原預留已 `RELEASED` 但庫存已被他買家買走（缺貨）；
     - (d) 原預留已 `CANCELLED_RESTOCKED` 或為空紀錄（`reacquire` 被拒／查無預留）。
  4. **恢復途中當機（情境 9、C）**：於 (3)(b) 單一交易內呼叫 `reacquire` 成功後、提交前注入崩潰／斷線回滾；接著將牆上 `Clock` 推進 **2 小時**（遠超過 30 分鐘寬限期）後重送同一付款事件。另測回滾後、重送前庫存恰好被別人買走的分支。
- **預期**　(1) 200 輪無論誰先完成，最終皆收斂為 `PAID` 與預留 `COMMITTED`；逾時先完成之路徑經 `reacquire` 恢復且**不另外送出 `commit_reservation`**。(2) `deadline` 與 `deadline + 30m` 均判定及時並轉 `PAID`；`deadline + 30m + 1ms` 一律判定不及時並裁決 `REFUND`（`LATE_PAYMENT`），絕不轉 `PAID`。(3) (a) `reacquire` 將 `HELD` 直轉 `COMMITTED`、訂單轉 `PAID`（`PAYMENT_RECOVERED`），後續遲到 `release` 成為 No-Op；(b) `RELEASED` 重扣轉 `COMMITTED`、訂單轉 `PAID`；(c) 僅回滾庫存 savepoint，訂單維持 `EXPIRED`、裁決 `REFUND`（`OUT_OF_STOCK`）並寫 `request_refund`；(d) 訂單維持 `EXPIRED`、寫 `ERROR`、裁決 `REFUND`（`STOCK_NOT_RECOVERABLE`）並寫 `request_refund`。(4) 中斷後整筆交易回滾（訂單仍 `EXPIRED`、預留仍 `RELEASED`、無 Inbox 殘留）；2 小時後重送因沿用不可變 `first_confirmed_at`，有貨時仍收斂為 `PAID` 與 `COMMITTED`（只扣一次、不誤退款），若期間已被買走則乾淨走 `OUT_OF_STOCK` 退款。
- **可查證據**　200 輪併發統計、三邊界時間點紀錄、`reacquire` 四分支 DB／Outbox／流水快照、情境 C 回滾與 2 小時後收斂紀錄。

<a id="ord-qa-09"></a>

### ORD-QA-09 買家與後台取消、必填原因規則、不開放後台取消待付款與退款完成收斂（對應情境 11、A）

- **前提與步驟**　以下每一子項皆使用獨立初始訂單：
  1. **待付款取消與已定案規則**：對 `PENDING_PAYMENT` 訂單分別呼叫：(a) 買家取消（`POST /api/v1/orders/{orderId}/cancel`，帶合法原因）；(b) **後台取消（`POST /api/v1/admin/orders/{orderId}/cancel`，帶合法原因）**。
  2. **取消原因一律必填邊界（含待付款）**：對 `PENDING_PAYMENT`、`PAID`、`PREPARING` 測缺值、空字串、全空白、含控制字元、trim 後 4 字與 501 字，以及 trim 後 5 字與 500 字（含中文與 emoji）。
  3. **已付款／備貨中取消**：對 `PAID` 與 `PREPARING` 分別由買家（`order:own:cancel`）與後台（`order:cancel`）取消；接著對同一訂單重複送出不同原因的取消請求。查詢買家詳情與後台詳情比對取消資訊。
  4. **不可取消狀態**：對 `SHIPPED`、`DELIVERED`、`COMPLETED`、`EXPIRED` 呼叫買家與後台取消。
  5. **付款後秒取消與取消後遲到付款（情境 A，各自獨立初始訂單）**：(a) 強制 `cancel_restock` 早於 `commit_reservation` 抵達 `inventory`；(b) 分別驗證三種取消後收到遲到付款事件：`CANCELLING`（已有有效付款 `P1`）收到同 `paymentId`（`P1`）與另一 `paymentId`（`P2`）、以及待付款直接取消之 `CANCELLED`（無有效付款）收到付款事件。
  6. **退款完成事件與情境 11**：對 `CANCELLING` 訂單投遞 `mercato.payment.refund_completed`：(a) **多付那筆（非 `settled_payment_id`）的退款先完成**；(b) 退款持續失敗／轉 `MANUAL_REVIEW`（無完成事件）；(c) 有效付款（`settled_payment_id`）退款完成（含人工結案後補發），再重送一次；(d) 異常事件（無裁決、金額不符、或有效付款被退但訂單為 `PAID`／`SHIPPED` 非取消中）。
- **預期**　(1) 買家取消 `PENDING_PAYMENT` 立刻轉 `CANCELLED`（`BUYER_CANCEL`）並寫出 `release_reservation`（無退款指令）；**後台取消 `PENDING_PAYMENT` 一律回 `409 INVALID_STATUS_TRANSITION`**（P0 不開放），並寫入 `order_transition_rejections` 與 IAM `DENIED` 審計。(2) 非法原因一律回 `400 INVALID_REQUEST` 不截斷；5 與 500 Unicode 字元通過。(3) `PAID`/`PREPARING` 取消轉不可逆 `CANCELLING`（`BUYER_CANCEL`/`STAFF_CANCEL`），同交易寫出 `mercato.inventory.cancel_restock` 與 `mercato.payment.request_refund`（`reasonCode: "ORDER_CANCELLED"`，不含原因文字與收件個資）；重複取消回 **`200 OK`**，保留首次原因、不寫歷程與審計；後台取消時買家詳情僅見 `cancelledBy: "PLATFORM"`，**不含後台原因與員工身分**。(4) 一律回 `409 INVALID_STATUS_TRANSITION` 並寫拒絕紀錄。(5) (a) 庫存收斂至 `CANCELLED_RESTOCKED` 零重複扣／補；(b) `CANCELLING` 收到同 `paymentId` 走 **#0 略過**（不新增裁決與退款指令），收到另一 `paymentId` 走 **#1 `DUPLICATE_PAYMENT`** 退款；待付款直接取消之 `CANCELLED` 收到遲到付款事件走 **#2 `ORDER_CANCELLED`** 退款。(6) 多付款項退款完成**不推進訂單**（維持 `CANCELLING`）；無完成事件維持 `CANCELLING`；有效付款退款完成轉 `CANCELLED`（`REFUND_COMPLETED`），重送 No-Op；異常事件拋 `NonRetryableEventException` 轉 `FAILED`。
- **可查證據**　待付款後台取消 409 紀錄、原因邊界矩陣、買家／後台詳情比對、情境 A 亂序收斂、多付先退仍為 `CANCELLING` 紀錄。

<a id="ord-qa-10"></a>

### ORD-QA-10 取消撞出貨 CAS 仲裁、後台履約、不支援改單號與完整狀態轉換矩陣（對應情境 10）

- **前提與步驟**　**下列每一子項與轉換矩陣每一格皆使用獨立初始訂單**，避免前置狀態汙染：
  1. **取消撞出貨（情境 10）**：對 `PREPARING` 訂單以 barrier 強制「買家取消 vs 出貨」與「後台取消 vs 出貨」兩種先後順序，再執行 **100 輪**併發競態。
  2. **後台履約正流程與出貨輸入驗證**：依序執行接單（`POST /api/v1/admin/orders/{orderId}/accept`）、出貨（`POST /api/v1/admin/orders/{orderId}/ship`）、標記送達（`POST /api/v1/admin/orders/{orderId}/deliver`）。出貨輸入測 `carrier` 缺值／空字串／trim 後 51 字／含控制字元，`trackingNumber` 缺值／51 字／含空白或非法符號（非英數字與連字號）。
  3. **已定案規則（P0 不支援修改物流單號）**：對已 `SHIPPED` 訂單重送 `ship`：(a) 相同 `carrier` 與 `trackingNumber`；(b) 不同 `trackingNumber`；(c) 不同 `carrier`。
  4. **完整狀態機與 API 操作表**：對 9 × 9 = 81 種狀態組合檢核狀態機服務僅允許[設計 §3.2](../design/ordering.md#32-轉換表) 之 11 種轉換；並逐格驗證 API 操作表（9 狀態 × 6 操作：買家取消、後台取消、接單、出貨、送達、確認收貨）。特別驗證買家／後台 API 被拒之主交易回滾後，`order_transition_rejections` 仍獨立提交留存；另加驗逾時掃描、自動完成排程與付款事件遇到狀態已變時**不寫入** `order_transition_rejections`。
- **預期**　(1) 100 輪每輪恰好 1 方 `200`、1 方 `409 INVALID_STATUS_TRANSITION`（附 `details: { currentStatus, action }`）：出貨勝出時為 `SHIPPED`、零 `cancel_restock` 與零 `request_refund`；取消勝出時為 `CANCELLING`、寫出 `cancel_restock` 與 `request_refund`、出貨記拒絕紀錄與 `DENIED` 審計。(2) `PAID → PREPARING`（`ACCEPT`）→ `PREPARING → SHIPPED`（`SHIP`，寫 `carrier`、`tracking_number`、`shipped_at`）→ `SHIPPED → DELIVERED`（`DELIVER`，寫 `delivered_at`）；非法物流欄位回 `400 INVALID_REQUEST`。(3) `SHIPPED` 重送同物流商同單號回 `200`（不寫歷程與審計）；**單號或物流商不同一律回 `409 INVALID_STATUS_TRANSITION`**。(4) 81 種組合與 API 操作表逐格吻合；重複操作（`PREPARING` 重接單、`DELIVERED` 重送達、`COMPLETED` 重確認收貨）回 `200` 不寫歷程；**僅買家與後台 API 操作遭拒時**於主交易回滾後以獨立交易留存 `order_transition_rejections`（`actor_type` 僅 `BUYER`、`STAFF`），排程與付款事件遇到狀態已變屬正常結果、**不寫入該表**；`order_status_history` 版本連續無缺口。
- **可查證據**　100 輪競態統計、出貨重送三情境結果、81 種轉換與 9×6 API 操作矩陣、獨立交易拒絕紀錄快照。

<a id="ord-qa-11"></a>

### ORD-QA-11 7 天鑑賞期自動完成與買家提前確認收貨（可注入 `Clock` 與併發安全）

- **前提與步驟**　使用可注入 `Clock`（嚴禁 `Thread.sleep`），各子項使用獨立 `DELIVERED` 訂單：
  1. **7 天自動完成精確邊界**：將 `Clock` 分別推進至 `delivered_at + 7d - 1ms` 與 `delivered_at + 7d` 觸發自動完成排程（專屬單執行緒 `ThreadPoolTaskScheduler`）；另驗證修改 `mercato.ordering.auto-complete.after`（如 3 天）生效，以及單筆失敗時不阻擋翻頁後續筆。
  2. **買家提前確認收貨**：對本人 `DELIVERED` 訂單呼叫 `POST /api/v1/orders/{orderId}/confirm-receipt`（權限點 `order:own:confirm_receipt`），並對已 `COMPLETED` 訂單重送一次；另對 `PENDING_PAYMENT`/`PAID`/`PREPARING`/`SHIPPED`/`CANCELLING`/`CANCELLED`/`EXPIRED` 各狀態（各自獨立訂單）呼叫確認收貨。
  3. **雙路徑併發**：以 barrier 讓買家確認收貨與滿 7 天自動完成排程同毫秒競爭同一筆 `DELIVERED` 訂單。
- **預期**　(1) `7d - 1ms` 維持 `DELIVERED`；滿 7 天後 CAS 轉 `COMPLETED`（`trigger_code = AUTO_COMPLETE`、`actor_type = SYSTEM`、`actor_id = null`、`completed_at` 等於注入 `Clock` 時間），設定參數生效。(2) 買家確認收貨轉 `COMPLETED`（`CONFIRM_RECEIPT`、`actor_type = BUYER`、`actor_id = buyer_id`）；已 `COMPLETED` 重送冪等回 `200` 不重寫歷程；其他 7 種狀態皆回 `409 INVALID_STATUS_TRANSITION` 並寫拒絕紀錄。(3) 併發競爭下僅一方寫入 `COMPLETED` 歷程（`order_version` 僅加 1），無重複歷程與 `5xx`。
- **可查證據**　±1 ms `Clock` 邊界紀錄、8 種狀態確認收貨回應表、併發競爭後 `order_status_history` 快照。

<a id="ord-qa-12"></a>

### ORD-QA-12 買家與後台查詢、對外單號檢索、游標分頁與後台個資遮罩／零明文 PII

- **前提與步驟**　建立多筆涵蓋不同狀態、時間與收件姓名的獨立訂單：
  1. **買家清單與詳情**：呼叫 `GET /api/v1/orders` 測預設 `size=20`、`size=1`、`size=100`、`size=0`、`size=101`、連續翻頁（驗證 `(created_at DESC, order_id DESC)` 不重不漏）、竄改游標或更換篩選條件沿用舊游標、以 `status` 與 `orderNo`（完全比對 vs 前綴／不存在）篩選；呼叫 `GET /api/v1/orders/{orderId}` 核對欄位。
  2. **後台清單篩選與個資遮罩**：呼叫 `GET /api/v1/admin/orders` 測 `status`、`orderNo`、`createdFrom`、`createdTo` 與游標分頁；以專設測試資料驗證[設計 §8.4](../design/ordering.md#84-遮罩規則) 全部姓名與手機遮罩情境：1 字漢字（`王`）、2 字漢字（`王明`）、3 字漢字（`王小明`）、4 字漢字（`歐陽小明`）、含擴充區漢字（非 BMP，驗證按 Unicode code point 計算）與表情符號、英文單名（`John`）、英文全名（`John Smith`）、以及手機（`0912345678`）。確認查詢 SQL 與回應皆不含地址欄位。
  3. **後台單筆詳情**：具 `order:read` 呼叫 `GET /api/v1/admin/orders/{orderId}`。
  4. **零明文 PII 全鏈路掃描**：使用具唯一辨識特徵的假收件人（姓名、手機如 `0987654321`、地址如 `台北市測試區機密路999號`）完成結帳、輸入錯誤 `400`、取消、履約與異常錯誤，事後全文搜尋：應用程式日誌（含 `toString` 與例外堆疊）、Outbox 事件、`mercato_iam.audit_logs`、`payment_decisions`、`checkout_requests.result_body`，並確認日誌亦不含 `content_hash`。
- **預期**　(1) 買家清單回第一項品項與總種類數（不含收件與物流）；`orderNo` 前綴或查無回空清單（`200`，非 `404`）；非法 `size`／竄改或錯綁游標回 `400 INVALID_REQUEST`；買家詳情含完整明細、金額、本人收件快照、物流與狀態歷程（僅狀態與時間，無後台原因／員工 ID）。(2) 後台清單**完全不含 `address` 欄位且查詢不讀地址**；遮罩精準符合：`王`→`○`、`王明`→`王○`、`王小明`→`王○明`、`歐陽小明`→`歐○明`、擴充區漢字／emoji 不切壞代理對、`John`→`J***`、`John Smith`→`J*** S***`、`0912-***-678`。(3) 後台詳情回完整姓名、手機、地址、買家編號與完整狀態歷程（含操作者與原因），且所有查詢回應帶 `Cache-Control: no-store`。(4) 全鏈路掃描明文手機、明文地址與 `content_hash` **全數零命中**。
- **可查證據**　分頁與篩選對照表、遮罩 9 案例 JSON 快照、後台清單無地址欄位證明、全鏈路 PII 零命中掃描報告。

<a id="ord-qa-13"></a>

### ORD-QA-13 跨模組事件契約、退款獨立 Topic、`CheckoutOrderLookup` 與孤兒掃描（對應情境 B）

- **前提與步驟**　
  1. **`mercato.order.created` 唯一事件與購物車扣減（端到端待 CT4＋OR4）**：完成一張訂單的完整生命週期（建單 → 付款 → 接單 → 出貨 → 送達 → 完成），檢查 `mercato.order.events.v1` 寫出筆數與內容；以 `mercato-core/contracts/json-schema/` 四份 JSON Schema（`order-created`、`payment-request-refund`、`payment-succeeded`、`payment-refund-completed`）雙邊驗證發布與消費。於跨模組整合環境，由真實買家登入 → 加購物車 → 結帳 → 以 Awaitility 等待購物車精準扣減；另故意注入購物車消費失敗轉 `FAILED`，同時觸發該筆結帳的取消與退款指令。
  2. **退款獨立命令 Topic（`mercato.payment.commands.v1`）**：觸發 5 種退款原因（`ORDER_CANCELLED`、`DUPLICATE_PAYMENT`、`LATE_PAYMENT`、`OUT_OF_STOCK`、`STOCK_NOT_RECOVERABLE`），核對 `mercato.payment.request_refund` 欄位（`partitionKey = checkoutId`、`idempotencyKey = "{paymentId}:refund"`、不含取消文字與收件個資）與唯一性（每筆需退付款僅一筆）。
  3. **`CheckoutOrderLookup` 與孤兒掃描（情境 B，端到端待庫存 B6＋OR8）**：以單句批次呼叫 `CheckoutOrderLookup` 覆蓋所有映射：`PENDING_PAYMENT`、`PAID`/`PREPARING`/`SHIPPED`/`DELIVERED`/`COMPLETED`（均映為 `PAID`）、`CANCELLING`、`CANCELLED`、`EXPIRED`、以及無訂單（含只有 `OPEN`/`VOIDED` 工作階段或完全無紀錄 → `NOT_FOUND`）；另注入 DB 查詢異常。最後於跨模組整合環境關閉排程、以 `Clock` 推進 46 分鐘後重啟孤兒掃描，驗證 6 種情境收斂。
- **預期**　(1) 每張訂單於全生命週期僅寫出 **1 筆** `mercato.order.created`（`aggregateType="order"`、`aggregateVersion=1`、`partitionKey=checkoutId`、`idempotencyKey="{orderId}:v1:created"`、`data.customerId == Token sub`、`data.items[]` 無重複 SKU、`data.expiresAt == paymentDeadlineAt`）；四份 JSON Schema 雙邊通過；真實結帳觸發購物車精準扣減；購物車失敗轉 `FAILED` 時，訂單、庫存與走獨立 topic 的退款指令完全不受阻擋。(2) 5 種退款指令均寫入 `mercato.payment.commands.v1`，每筆付款僅 1 筆。(3) `CheckoutOrderLookup` 每個傳入 `checkoutId` 必有對應結果，DB 異常時**必須拋出例外**（絕不回 `NOT_FOUND` 或空 Map）；情境 B 中已付款補 `Commit`、取消補 `CancelRestock`、逾時／不存在執行 `Release`、`PENDING_PAYMENT` 與查詢失敗 Fail-Safe 跳過並告警。
- **可查證據**　`mercato.order.events.v1` 與 `mercato.payment.commands.v1` Outbox 快照、JSON Schema 驗證報表、`CheckoutOrderLookup` 映射與例外注入結果、情境 B 6 分支收斂紀錄。

<a id="ord-qa-14"></a>

### ORD-QA-14 雙 Realm 權限點隔離、買家防 IDOR 與後台 IAM 審計交易一致性

- **前提與步驟**　
  1. **IAM Migration 與設定**：驗證 `iam/V5__add_order_confirm_receipt_permission.sql` 可重複執行不失敗；核對 `Permissions`、`TokenRolePermissions`（`BUYER` 具 `order:own:confirm_receipt`）與 `AuditFieldFilter`（`order` 白名單僅 `status`、`version`、`carrier`、`trackingNumber`）。
  2. **11 支端點 × 多類身分權限矩陣（每格獨立請求）**：
     - 未登入／無效／過期 Token；
     - 停權／非 `ACTIVE` 買家（測 `database` 與 `token` 模式）與停用員工；
     - 買家分別缺少 `checkout:own:create`、`order:own:read`、`order:own:cancel`、`order:own:confirm_receipt`；
     - 員工 Token（`mercato-staff`）呼叫 5 支買家端點；買家 Token（`mercato-buyer`）呼叫 6 支後台端點；
     - 單一權限點員工：僅 `order:read`、僅 `order:ship`、僅 `order:cancel`，以及 `OPS_ADMIN`／`SUPER_ADMIN`。
  3. **買家跨帳號隔離（防 IDOR）**：買家乙以買家甲之 `orderId` 呼叫詳情、取消、確認收貨，或以買家甲之 `orderNo` 查清單，並於 Body 夾帶買家甲的 `buyerId`。
  4. **後台 IAM 審計交易一致性**：依序執行後台接單、出貨、送達、取消（各測成功、重複 `200`、業務 `404`/`409`、`400` 與讀取查詢），並注入 `AuditLogWriter` 寫入失敗，查驗 `mercato_iam.audit_logs`。另確認買家所有操作不寫審計。
- **預期**　(1) V5 可重跑、白名單精準。(2) 未登入回 `401 UNAUTHENTICATED`；停權／非 `ACTIVE` 買家於 `database` 模式立即回 `403 ACCOUNT_NOT_ACTIVE`、`token` 模式最慢於 Access Token 到期後失效，非 `ACTIVE` 員工回 `403 ACCOUNT_NOT_ACTIVE`；缺對應權限點或跨 Realm 一律回 `403 FORBIDDEN`。(3) 買家乙存取買家甲單筆訂單一律回 `404 NOT_FOUND`（不洩漏存在性），清單回空清單，買家甲訂單毫無變動。(4) 後台成功寫入（`ORDER_ACCEPT`、`ORDER_SHIP`、`ORDER_DELIVER`、`ORDER_CANCEL`）與訂單更新**同交易**寫入審計（注入失敗時訂單一併回滾），前後狀態僅含白名單 4 欄、`metadata` 含 `orderNo`、`ORDER_CANCEL` 含 `reason`；`404`/`409` 回滾後以獨立交易寫 `DENIED`（`metadata` 加 `code`、`currentStatus`）；重複 `200`、`400`、讀取查詢（含查看詳情）與買家自助操作**皆不寫**審計。
- **可查證據**　11 端點 × 身分權限矩陣、跨帳號隔離快照、審計 JSON 與審計失敗回滾證明。

<a id="ord-qa-15"></a>

### ORD-QA-15 RFC 9457 錯誤契約、優先序、路徑參數邊界、等鎖逾時與無死鎖保證

- **前提與步驟**　各子項使用獨立資料：
  1. **RFC 9457 與錯誤優先序**：逐一觸發 11 支端點全部錯誤碼（`401`、`403`、`400`、`404`、`409` 六種代碼：`IDEMPOTENCY_KEY_CONFLICT`、`CHECKOUT_IN_PROGRESS`、`ITEM_UNAVAILABLE`、`PRICE_CHANGED`、`OUT_OF_STOCK`、`INVALID_STATUS_TRANSITION`、`429`、`503`、`500`）與多錯誤組合：(a) 未登入＋非法輸入；(b) 跨 Realm／缺權限＋非法輸入；(c) 缺必填標頭／壞 JSON 同時缺權限點；(d) 非法 `{orderId}`＋不存在；(e) 不存在的訂單＋非法狀態操作。
  2. **路徑參數非法值邊界**：針對含 `{orderId}` 之端點（買家／後台詳情、取消、確認收貨、接單、出貨、送達），僅測試**能到達端點之非法值**（含點號 `ord.bad`、URL 編碼空白 `ord%20bad`、65 字元字串；**不以空字串或未編碼斜線 `/` 測路徑參數**）。
  3. **依賴異常包裝**：注入 `catalog.api` 與 `inventory.api` 拋出例外（含 `IllegalArgumentException`）。
  4. **鎖逾時、單句／整筆逾時與提交斷線**：以獨立 DB 連線持鎖不放，分別對結帳、狀態轉換、付款消費者（確認於 `InboxGuard` 前設定逾時）與結帳接手等待測試 `SET LOCAL lock_timeout = '3s'`、`statement_timeout = '5s'`、整筆交易 10 秒上限，以及訂單操作於 `COMMIT` 當下斷線。
  5. **鎖順序無死鎖驗證**：20 條連線對同一批訂單與庫存隨機執行 60 次（共 1,200 次）付款、逾時、取消、接單、出貨、送達混合操作。
- **預期**　(1) 全部錯誤為 `application/problem+json`，含 `code`、`correlationId`、`Cache-Control: no-store`，`500` 不洩漏內部細節；優先序嚴格遵守 **`401 → 403 → 400 → 404 → 409`**，`503`/`500` 不排順序；缺必填標頭／壞 JSON 同時缺權限點時不斷言 `400` 與 `403` 先後，只確認無任何資料異動。(2) 合法可達之路徑非法值皆由端點驗證回 `400 INVALID_REQUEST`（待 OR1 OpenAPI 複核是否部分端點規格為 `404`）。(3) 下游 `IllegalArgumentException` 由 `ordering` 包裝後一律回 `503 SERVICE_UNAVAILABLE`（絕不誤轉 `400`），遞增 `mercato_ordering_dependency_failures_total{dependency}`。(4) 等鎖逾 3 秒（`55P03`）時一般寫入回 `503` 零變更並遞增 `mercato_ordering_lock_timeouts_total{operation}`，結帳接手等請求鎖逾時轉為等待最終回 `409 CHECKOUT_IN_PROGRESS`（非 `503`）；訂單操作提交斷線回 `500 INTERNAL_ERROR`。(5) 1,200 次混合操作零 PostgreSQL 死鎖（`40P01` 為 0）。
- **可查證據**　逐錯誤與複合錯誤 RFC 9457 對照表、路徑非法值回應表、依賴包裝與等鎖逾時紀錄、1,200 次壓測死鎖計數（0）。

<a id="ord-qa-16"></a>

### ORD-QA-16 資料模型約束（V2 Migration）、不可竄改 Trigger、零 SQL `NOW()` 與模組邊界（`arch-tests`）

- **前提與步驟**　
  1. **V2 Migration 與約束矩陣**：於全新 PostgreSQL 18.7 依序套用 `V1` 與 `V2__create_checkout_and_order_tables.sql`，直接對 `mercato_ordering` 逐一注入非法資料：
     - 唯一約束（`23505`）：重複 `(buyer_id, idempotency_key)`、同一 `request_id` 建第二筆 `OPEN`/`ORDERED` 工作階段（`uq_checkout_sessions_live`）、重複 `order_no`、同一 `(checkout_id, seller_id)` 第二張訂單、同一 `checkout_id` 第二筆 `SETTLED` 裁決（`uq_payment_decisions_settled`）。
     - CHECK 約束（`23514`）：`chk_checkout_requests_result`（含 NULL 漏洞：`COMPLETED` 缺 `result_status` 或 `409` 缺 `result_code`）、`order_no` 含 `O`/`I`/`L`/`U`、台幣非 100 倍數、金額不平衡、狀態與 `paid_at`/`shipped_at`/`carrier`/`tracking_number`/`delivered_at`/`completed_at` 不一致、非法手機格式、`order_status_history` 首筆有 `from_status` 或 `actor_type`/`actor_id` 不符、`payment_decisions` 缺 `refund_reason`。
     - Append-only 雙 Trigger：對 `order_items`、`order_status_history`、`payment_decisions` 執行 `UPDATE`、`DELETE`、`TRUNCATE`；另確認 `order_recipients` 不加 Trigger（保留日後依法刪除能力）但應用程式無更新方法。
  2. **零 SQL `NOW()` 與可注入 `Clock`**：檢視 `ordering` 模組全部業務 SQL、程式碼與 `mercato_ordering` 資料表定義，確認無 `NOW()`/`CURRENT_TIMESTAMP` 且時間欄位無 DB `DEFAULT`，所有時間戳完全等於注入 `Clock` 之 UTC 值。
  3. **模組邊界（`arch-tests`）**：執行 `arch-tests/`（ArchUnit＋Spring Modulith）並驗證查詢效能索引（50 萬筆基準下使用 `idx_orders_buyer`/`created`/`status_created`/`payment_due`/`auto_complete`）。
- **預期**　所有非法寫入分別遭 `23505`、`23514`、`23502`、`23503` 或 `prevent_mutation` Trigger 拒絕。`ordering` 模組業務 SQL 與資料表零 `NOW()`/`CURRENT_TIMESTAMP` 與預設時間值。`arch-tests/` 全綠：獨佔 `mercato_ordering` Schema、無跨 Schema FK／JOIN／View、單向相依 `payment → ordering → inventory → catalog` 零循環、`ordering` 不依賴 `payment` 與 `cart` 程式碼。
- **可查證據**　Flyway 執行紀錄、DB 約束與 Trigger 錯誤碼矩陣、靜態檢查零 `NOW()` 報告、CI `arch-tests` 報表。

<a id="ord-qa-17"></a>

### ORD-QA-17 可觀測性指標、LGTM 9 條試跑告警、P0a 20 連過與後續階段驗收（P0b／P1／P2）

- **前提與步驟**　分為三階段執行：
  1. **模組內指標與日誌／Trace（OR4～OR8 可測）**：檢查應用啟動時全部訂單計數器以 0 註冊；依序觸發各結帳結果、租約接手、補償、限流放行、依賴失敗、狀態轉換與拒絕、付款裁決、排程健康與失敗、等鎖逾時，以及 2 個秒數 Gauge（`mercato_ordering_overdue_pending_seconds`、`mercato_ordering_oldest_cancelling_seconds`，含 30 秒快取與連續失敗回 NaN）。核對 `/actuator/prometheus`、Loki 日誌與 Tempo Trace。
  2. **LGTM 9 條試跑告警、CI 20 連過與 P0b 壓測（OR9／待 Dennis 建置 Grafana 訂單告警規則）**：
     - 於實際服務＋Grafana LGTM 環境驗證全部 **9 條試跑告警**：(1) 付款事件／指令 topic `FAILED` 5 分鐘 ≥ 1、(2) `stock_not_recoverable` 5 分鐘 ≥ 1、(3) 逾時掃描停擺（最舊逾期 > 120 秒持續 5 分鐘）、(4) 補償失敗 5 分鐘 ≥ 1、(5) 取消遲未完成（最久 `CANCELLING` > 24 小時）、(6) 限流失效放行 5 分鐘 ≥ 10、(7) 結帳 5xx > 1% 且請求數 ≥ 100、(8) 寬限期缺貨退款 1 小時 ≥ 5、(9) 異常操作拒絕轉換 5 分鐘 ≥ 20。**時間窗驗證規則**：持續 5 分鐘等條件**不適用程式內可注入 `Clock`**，改以期限已過之過期測試資料搭配真實等待驗證；24 小時類規則可於隔離環境暫調門檻確認觸發與恢復後還原，並於驗收紀錄記載正式門檻值（24 小時）。
     - CI 執行全部 16 項失敗情境與 R1／R2 **連續 20 次全數通過**（每輪檢核不變量 I1–I10）；P0b 固定硬體執行 1,000 併發搶最後 1 件與 200 RPS 基準壓測。
  3. **P1／P2 演進**：
     - **P1 前台（Nuxt）與後台（React）SPA**：結帳確認頁產生 `Idempotency-Key`、`CHECKOUT_IN_PROGRESS`/`429`/`503`/斷線同鍵重試、變價／缺貨／不可購確認後換新鍵、以 `paymentDeadlineAt` 倒數、重整查詳情而非以 201 判現態、取消一律必填原因並提醒禁填個資、後台列表直接呈現後端遮罩文字、出貨單號二次確認。
     - **P1 功能擴充**：運費與優惠券（雜湊升版本 2）、常用地址簿（訂單仍存快照）、物流送達 Webhook、更正物流單號操作（保留舊值＋審計）、帳號註銷 `AccountDeactivationCheck`、以及收件個資保存期限清除（含 `checkout_requests.content_hash` 同步處理）。
     - **P2 平台化與拆服務**：多賣家拆單（同 `checkout_id` 多張子訂單、`CheckoutOrderLookup` 合併狀態）、賣家端權限隔離、退換貨與部分退款（退款指令改以訂單為單位）、多幣別、以及拆服務後兩段式補償與寬限期恢復。
- **預期**　全部**計數器**啟動以 0 註冊、交易提交後遞增（秒數與時間戳 Gauge 不適用歸零註冊），且全部指標**不含** `buyerId`/`orderId`/`checkoutId`/`paymentId`/`skuId`/`orderNo` 等高基數標籤：
  - `mercato_ordering_checkouts_total{result}`、`mercato_ordering_checkout_takeovers_total{action}`、`mercato_ordering_checkout_compensations_total{result}`、`mercato_ordering_rate_limit_bypassed_total`、`mercato_ordering_dependency_failures_total{dependency}`
  - `mercato_ordering_transitions_total{trigger}`、`mercato_ordering_transition_rejections_total{action}`、`mercato_ordering_payment_decisions_total{result}`
  - `mercato_ordering_overdue_pending_seconds`、`mercato_ordering_oldest_cancelling_seconds`、`mercato_ordering_scan_last_success_epoch_seconds{job}`、`mercato_ordering_scan_failures_total{job}`、`mercato_ordering_lock_timeouts_total{operation}`、`mercato_outbox_failed_total{topic}`。
  Loki／Tempo 可依 `correlationId`、`traceparent`、`checkout_id`、`order_id`、`order_no` 串聯完整事件鏈；9 條試跑告警正確觸發與恢復；CI 20 連過全綠；P1／P2 不破壞 P0 不變量與個資防護保證。
- **可查證據**　`/actuator/prometheus` 快照、Loki／Tempo 關聯查詢、Grafana 9 條告警截圖、CI 20 連過紀錄、P0b 壓測報告與 P1／P2 實測紀錄。

## 規格差異與依據

1. **已定案兩項產品規則（對齊 [設計 §3.2、§17.2、§17.3](../design/ordering.md#173-已定事項)）**：
   - **P0 不開放後台取消待付款訂單**：僅買家可自助取消 `PENDING_PAYMENT`（15 分鐘未付自動逾時釋放），後台對 `PENDING_PAYMENT` 呼叫取消一律回 `409 INVALID_STATUS_TRANSITION`。對應 ORD-QA-09、10。
   - **P0 不支援修改已出貨物流單號**：`SHIPPED` 狀態重送相同物流商與單號回 `200`，不同則回 `409 INVALID_STATUS_TRANSITION`；更正單號操作留待 P1（保留更正前值並寫審計）。對應 ORD-QA-10、17。
2. **取消原因一律必填與結帳僅收 `expectedPriceMinor`（對齊 [PRD v1.1](prd-srs.md) 與 [設計 §4.6、§6.1、§17.1](../design/ordering.md#171-與其他文件的差異)）**：
   - 取消原因（含待付款 `PENDING_PAYMENT`）一律必填 5～500 Unicode 字元，避免取消與付款併發時因缺原因失敗；重複取消回 `200` 並保留首次原因。對應 ORD-QA-09。
   - 結帳僅收並比對 `expectedPriceMinor`，P0 不收 `expectedPriceVersion`；對外單號 `orderNo` 僅用於前後台清單完全比對，路徑一律使用 `orderId`。對應 ORD-QA-02、12。
3. **跨模組契約與錯誤碼對齊（對齊 [ADR-0016](../adr/ADR-0016-checkout-lease-and-single-payment-decision.md) 與 [設計 §七、§十一、§17.1](../design/ordering.md#171-與其他文件的差異)）**：
   - 訂單事件 P0 僅發 `mercato.order.created`（`mercato.order.events.v1`，每張訂單一筆、`data.customerId` 為買家 Token `sub`）；付款退款改走獨立命令 topic `mercato.payment.commands.v1`（`mercato.payment.request_refund`），確保購物車扣減失敗不阻塞退款。對應 ORD-QA-13。
   - 同鍵不同內容統一為 `409 IDEMPOTENCY_KEY_CONFLICT`；共用數量上限配置統一為 `mercato.purchase-limits.*`；權限點採用現有 `order:read`/`order:ship`/`order:cancel` 並新增 `order:own:confirm_receipt`（IAM `V5`）。對應 ORD-QA-02、04、14。
   - 中斷後接手（K8）若工作階段未滿 2 分鐘即沿用保存的 `checkout_id`、價格與期限，滿 2 分鐘則作廢釋放並換新 `checkout_id` 重檢；寬限期恢復於 P0 單體內採單一交易，P2 拆服務再改兩段式。對應 ORD-QA-05、08。
