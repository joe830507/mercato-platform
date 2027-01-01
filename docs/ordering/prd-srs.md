# 模組五：結帳與訂單（Checkout & Ordering）PRD & SRS

> **文件用途**：作為 `mercato` 模組五「結帳與訂單（`ordering`）」的產品需求（PRD）與軟體需求規格（SRS）單一事實來源（SSOT），供架構設計（SA/SD）、OpenAPI 契約、介面規格（UI）、後端分波實作（API/DB）、測試追蹤矩陣（RTM）與維運監控基線直接參照。
> **依據文件**：[`mercato.md`](../mercato.md) v1.5.1、[`ADR-0001`](../adr/ADR-0001-naming-schema-per-module-and-boundary-enforcement.md)、[`ADR-0003`](../adr/ADR-0003-postgresql-conditional-update-for-inventory.md)、[`ADR-0004`](../adr/ADR-0004-transactional-outbox-and-event-publisher-abstraction.md)、[`ADR-0005`](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md)、[`ADR-0012`](../adr/ADR-0012-jooq-data-access.md)、[`p0a-test-plan.md`](../p0a-test-plan.md)、[`docs/iam/prd-srs.md`](../iam/prd-srs.md)、[`docs/catalog/prd-srs.md`](../catalog/prd-srs.md)、[`docs/inventory/prd-srs.md`](../inventory/prd-srs.md)、[`docs/design/inventory.md`](../design/inventory.md)、[`docs/cart/prd-srs.md`](../cart/prd-srs.md)
> **所屬模組**：`ordering`（PostgreSQL Schema：`mercato_ordering`）
> **版本與狀態**：v1.1（2027-01-02）— 依 [`docs/design/ordering.md`](../design/ordering.md) 更正契約：事件欄位 `customerId`、每張訂單一筆建立事件、付款與退款走指令 topic、權限點名稱、取消原因一律必填、重複取消回 `200`、只收 `expectedPriceMinor`。v1.0（2027-01-01）依據 Owner 逐條拍板之模組五 5 項核心業務決策與 `ADR-0005` 定稿；業務決策與數值未變
> **關聯設計文件**：[`docs/design/ordering.md`](../design/ordering.md)、[`ADR-0016`](../adr/ADR-0016-checkout-lease-and-single-payment-decision.md)
> **需求編號空間**：功能需求 `ORD-FR-001` ～ `ORD-FR-010`、非功能需求 `ORD-NFR-001` ～ `ORD-NFR-005`

---

## 一、文件資訊、產品背景、需求編號與階段範圍

### 1.1 產品背景與模組定位

結帳與訂單（`ordering`）是 `mercato` 電商平台 P0a 交易核心（涵蓋第 7、9、10、11 項）的中樞樞紐，負責將買家在購物車選定的商品轉化為具法律與帳務效力的不可變交易契約，並作為**全站唯一競態仲裁點（Single Arbitration Point）**，統一收斂付款確認、15 分鐘付款逾時、買家／後台取消與後台出貨等併發狀態轉換。

本模組的架構與業務邊界遵循以下核心原則：
- **唯一競態仲裁點（對齊 [`ADR-0005`](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md)）**：所有改變訂單生命週期的操作一律收斂至 `mercato_ordering.orders` 單一本地資料庫交易的狀態 CAS（Compare-And-Swap），並於同一 ACID 交易內寫入不可變狀態歷程（`order_status_history`）與標準庫存 Outbox 指令（`Commit`、`Release`、`CancelRestock`），徹底消滅跨模組中斷空窗。
- **預留與建單分離交易**：結帳嚴格依「冪等查核 → 商品可售驗證 → 價格防呆比對 → 庫存預留 → 建立訂單」順序執行；呼叫 `inventory` 預留時外層不可已有訂單交易，建單失敗立即補償釋放，遺漏者由 `inventory` 孤兒預留掃描反查 `CheckoutOrderLookup` 兜底。
- **快照不可變與 P0 精簡模型**：下單當下鎖死商品明細快照（品名、規格、單價、數量）與買家收件資訊快照（姓名、手機、地址），後續賣家改價或下架不影響既有訂單；P0 以單一自營賣家、免運零折扣、台幣（`TWD`）上線，同時完整保留 `checkout_id`、`seller_id` 與金額明細欄位供 P1／P2 平滑演進。
- **個資最小揭露與強制審計**：後台訂單列表一律遮罩收件人姓名與手機且不顯示地址，僅具權限員工進入單筆詳情頁始可見完整收件資訊；所有後台寫入操作皆寫入 IAM 審計紀錄，應用程式日誌與審計明細嚴禁記錄明文手機與地址。

### 1.2 專案階段範圍與明確不做（Non-Goals）

| 階段 | 定位 | 本模組（`ordering`）涵蓋範圍 |
| :--- | :--- | :--- |
| **P0（本階段實作）** | 單一自營賣家交易仲裁核心 | `(buyer_id, Idempotency-Key)` 冪等結帳與 `checkout_id` 綁定；即時回源 `catalog` 驗證上下架與價格防呆比對（變價回 `409 PRICE_CHANGED` 且絕不預留庫存）；預留庫存與建單分離交易＋失敗補償；不可變訂單明細快照與收件資訊快照；對外人類可讀唯一訂單編號（`ORD-YYYYMMDD-XXXXXX`）；P0 固定免運（`shipping_fee = 0`）、零折扣（`discount_amount = 0`）、幣別 `TWD`（保留擴充欄位）；15 分鐘固定付款期限與逾時掃描；付款確認防雙重付款（`settled_payment_id`）與不可變 `first_confirmed_at` 驅動 30 分鐘寬限期恢復（`ReReserveAndCommit`）；出貨前買家與後台皆可取消＋取消撞出貨單一 DB CAS 仲裁；後台接單／出貨／手動標記送達；送達滿 7 天鑑賞期自動完成與買家提前確認收貨；不可變狀態歷程；後台列表 PII 遮罩、詳情頁權限控管與 IAM 審計；實作 `CheckoutOrderLookup` 與下單後觸發購物車精準扣減 |
| **P1（前台與營運體驗擴充）** | 地址簿、促銷基礎與物流對接 | 買家常用收件地址簿管理與結帳帶入；運費規則與基礎優惠券／折扣試算；真實物流商追蹤串接與物流送達 Webhook（取代手動標記送達）；買家前台（Nuxt）結帳與訂單追蹤頁、後台（React）訂單管理 SPA；買家帳號註銷前之未完成訂單檢查（`AccountDeactivationCheck`） |
| **P2（多賣家平台化與售後）** | 多賣家拆單與退換貨售後 | 單一 `checkout_id` 依 `seller_id` 拆分為多張賣家子訂單（一次付款、分店履約）；賣家端（`SELLER_OWNER`／`SELLER_STAFF`）接單、出貨與權限隔離；`SHIPPED`／`DELIVERED` 後之退換貨流程與部分退款；多幣別支援與獨立服務拆分（Kafka 事件匯流排） |

#### P0 明確不做（Non-Goals）

以下項目明確排除於 P0 範圍之外，避免需求蔓延與過度設計：
1. **常用收件地址簿**：P0 每次結帳皆由前端直接傳入收件人姓名、手機、地址並鎖定為該筆訂單快照，不提供買家地址簿 CRUD（留待 P1）。
2. **運費、優惠券與折扣計算**：P0 固定免運（`shipping_fee = 0`）且無任何優惠券、滿額折抵或會員折扣（`discount_amount = 0`），不建置計價引擎或促銷規則（留待 P1／P2，但保留金額欄位）。
3. **多賣家拆單**：P0 為單一自營賣家上線，每次結帳僅建立一筆訂單，不實作跨賣家拆單與子訂單管理（留待 P2，但保留 `checkout_id` 與 `seller_id` 欄位）。
4. **退換貨與部分退款**：訂單進入 `SHIPPED` 之後 P0 一律不可取消，亦不提供退貨單、換貨單或部分品項退款（留待 P2）。
5. **真實物流商串接與物流 Webhook**：P0 出貨由後台營運手動填入物流商名稱與追蹤單號，送達由後台手動標記，不串接第三方物流 API 或 Webhook（留待 P1／P2）。
6. **客服工作台與客訴工單**：不提供客服專員對話介面、代客下單或客訴工單系統（隨 `mercato-chat` 留待 P3 以後）。

### 1.3 需求編號索引（供 QA RTM 與 SA/SD 參照）

#### 功能需求（Functional Requirements）

| 需求編號 | 名稱 | P0 範圍 | P1 / P2 預留 |
| :--- | :--- | :--- | :--- |
| `ORD-FR-001` | 冪等結帳與即時價格防呆比對 | `POST /api/v1/checkouts` 強制帶 `Idempotency-Key`（以 `(buyer_id, Idempotency-Key)` 綁定 `checkout_id`）與預期單價；不同內容重用同鍵回 `409 IDEMPOTENCY_KEY_CONFLICT`；依序檢查可售性（`409 ITEM_UNAVAILABLE`）與即時價格（`409 PRICE_CHANGED` 附最新價），異常即擋單且**絕不預留庫存** | P1：接入運費與優惠券校驗 |
| `ORD-FR-002` | 預留庫存與建單分離交易及失敗補償 | 先於無外層訂單交易下呼叫 `inventory` 預留（缺貨回 `409 OUT_OF_STOCK` 附完整缺貨清單）；成功後再開啟本地交易建單與寫出訂單事件；建單失敗即補償釋放庫存並要求重試換新 `checkout_id`，遺漏者由孤兒預留掃描反查兜底 | P2：跨賣家拆單仍共用單一 `checkout_id` 預留 |
| `ORD-FR-003` | 訂單明細快照、收件快照、對外單號與 P0 金額規則 | 內部主鍵 UUID＋唯一可讀對外單號（`ORD-YYYYMMDD-XXXXXX`，不暴露每日單量）；下單鎖死商品明細快照與收件人姓名／手機／地址快照；P0 固定 `TWD`、`shipping_fee = 0`、`discount_amount = 0`，保留 `subtotal`／`shipping_fee`／`discount_amount`／`total_amount` | P1：常用地址簿、運費／優惠券；P2：多幣別 |
| `ORD-FR-004` | 15 分鐘固定付款期限與逾時掃描 | 建單寫入不可變 `payment_deadline_at = created_at + 15m`；付款明確失敗維持 `PENDING_PAYMENT` 與預留供期限內換卡重試且不延時；逾時掃描以單一交易 CAS 轉 `EXPIRED` 並寫出 `Release` 指令 | P2：依商品類型支援可配置付款期限 |
| `ORD-FR-005` | 付款確認、防雙重付款與 30 分鐘寬限期恢復 | 以 `settled_payment_id` 鎖定唯一有效付款（多付自動退款）；每個 `paymentId` 只裁決一次；以不可變 `first_confirmed_at` 判斷 30 分鐘寬限期：`PENDING_PAYMENT` 轉 `PAID` 送 `Commit`、`EXPIRED` 呼叫 `ReReserveAndCommit`（成功轉 `PAID`，缺貨維持 `EXPIRED` 並退款）、逾寬限期或已取消一律退款 | P2：拆單結帳多訂單批次推進 `PAID` |
| `ORD-FR-006` | 買家與後台取消及「取消撞出貨」CAS 仲裁 | `PENDING_PAYMENT` 買家自助取消（必填原因）立刻轉 `CANCELLED` 並送 `Release`；`PAID`／`PREPARING` 買家自助（必填原因）或後台協調（必填原因＋審計）取消轉不可逆 `CANCELLING`、同交易送 `CancelRestock` 並觸發全額退款，退款完成轉 `CANCELLED`；取消與出貨同時抵達 `PREPARING` 由 DB CAS 決唯一勝方；`SHIPPED` 後不可取消 | P2：退換貨、部分取消與部分退款 |
| `ORD-FR-007` | 後台履約（接單、出貨、標記送達）與不可變狀態歷程 | 後台營運執行接單（`PAID → PREPARING`）、填物流商與追蹤單號出貨（`PREPARING → SHIPPED`）、手動標記送達（`SHIPPED → DELIVERED`）；所有轉換走嚴格轉換表 CAS，非法轉換回 `409` 並留紀錄；每次成功轉換同交易寫入不可變 `order_status_history` | P1/P2：物流 Webhook 自動更新送達；P2：賣家自助履約 |
| `ORD-FR-008` | 7 天鑑賞期自動完成與買家確認收貨 | `DELIVERED` 滿 7 天（可設定參數，測試以注入 `Clock` 驗證）由背景排程 CAS 自動轉 `COMPLETED`；買家可隨時提前按「確認收貨」立刻 CAS 轉 `COMPLETED` | P2：串接撥款結算觸發 |
| `ORD-FR-009` | 買家與後台查詢、PII 遮罩與 IAM 審計 | 前後台清單皆可依對外單號完全比對查詢；買家僅可查本人訂單（越權回 `404`）；後台列表遮罩收件人姓名與手機且不顯示地址，詳情頁具 `order:read` 始見完整收件資訊；後台寫入全寫 IAM 審計，日誌與審計禁留明文手機與地址 | P1：後台與前台查詢畫面整合 |
| `ORD-FR-010` | `CheckoutOrderLookup` 實作與購物車精準扣減聯動 | 實作 `inventory.api.CheckoutOrderLookup` 供孤兒預留掃描反查訂單狀態（維持單向相依 `ordering → inventory`）；建單成功後透過訂單事件觸發購物車精準扣減（按購買數量扣減，扣減失敗不回滾訂單與庫存） | P2：拆單結帳整批反查與扣減 |

#### 非功能需求（Non-Functional Requirements）

| 需求編號 | 類別 | 核心目標 |
| :--- | :--- | :--- |
| `ORD-NFR-001` | 併發仲裁與交易不變量 | 單一本地交易狀態 CAS＋同交易寫 Outbox，嚴格守住 `p0a-test-plan.md` 不變量 I1–I7（及 I8–I10），P0a 16 項失敗情境與 R1／R2 於 CI 連續 20 次全數通過 |
| `ORD-NFR-002` | 冪等性、重試安全與限流保護 | `(buyer_id, Idempotency-Key)` 結帳冪等、`settled_payment_id` 防雙重付款、Outbox／Inbox 投遞重試不重複生效；結帳限流（每買家每分鐘 10 次，同 key 僅首次計次，Redis 100ms 逾時 Fail-Open） |
| `ORD-NFR-003` | 可控時間與零 SQL `NOW()` | 所有時間判斷與寫入（15 分鐘期限、30 分鐘寬限期、7 天自動完成、狀態歷程）一律使用應用層注入之 `Clock`（UTC `TIMESTAMPTZ`），業務 SQL 嚴禁使用 `NOW()` 或 `CURRENT_TIMESTAMP` |
| `ORD-NFR-004` | 可觀測性與零明文 PII 防護 | 全面對接 OpenTelemetry 與 Grafana LGTM，以 `checkout_id`、`order_id`、`correlationId`、`traceparent` 串聯追蹤；指標標籤遵守低基數規範；應用程式日誌與 IAM 審計明細嚴禁輸出明文手機與地址 |
| `ORD-NFR-005` | 模組隔離與 P1／P2 擴充性 | 獨佔 `mercato_ordering` Schema，禁跨 Schema FK／`JOIN`，由 `arch-tests/`（ArchUnit＋Spring Modulith）於 CI 把關；預留 `checkout_id`、`seller_id` 與金額明細欄位支援 P1／P2 演進 |

---

## 二、角色與權限矩陣（接軌模組一 IAM）

本模組完全對接 [`docs/iam/prd-srs.md`](../iam/prd-srs.md) 的雙 Realm 隔離（`mercato-buyer` 與 `mercato-staff` 嚴格分離）、帳號狀態即時查核與資料驅動 RBAC（後端一律以權限點把關，不在業務邏輯寫死角色名稱）：

| 角色 | 所屬 Realm / 授權範圍 | 階段狀態 | 本模組操作權限與邊界 |
| :--- | :--- | :--- | :--- |
| **已登入買家（`ROLE_BUYER`）** | `mercato-buyer`（`ACTIVE` 狀態） | **P0 啟用** | 可呼叫買家端結帳與訂單端點（`/api/v1/checkouts`、`/api/v1/orders/**`）：建立結帳、查詢本人訂單列表（含對外單號查詢）與詳情、取消本人 `PENDING_PAYMENT`／`PAID`／`PREPARING` 訂單、對本人 `DELIVERED` 訂單執行確認收貨；**嚴格限存取本人訂單**，存取他人訂單回 `404 NOT_FOUND`；帳號非 `ACTIVE`（停權／停用／註銷）一律回 `403 ACCOUNT_NOT_ACTIVE` |
| **未登入訪客（`GUEST`）** | 無 Token／匿名 | **P0 拒絕** | 存取任何結帳或訂單端點一律回傳 `401 UNAUTHENTICATED` |
| **平台營運（`OPS_ADMIN`）／超級管理員（`SUPER_ADMIN`）** | `mercato-staff`（強制 MFA）<br/>`scope_type = PLATFORM` | **P0 啟用** | 透過後台端點（`/api/v1/admin/orders/**`）與資料驅動權限點操作：<br/>- `order:read`：查詢後台訂單列表（收件人姓名與手機遮罩、不顯示地址）與單筆訂單詳情（可見完整收件資訊以便出貨）及狀態歷程<br/>- `order:ship`：接單（`PAID → PREPARING`）、出貨（`PREPARING → SHIPPED`）、標記送達（`SHIPPED → DELIVERED`）<br/>- `order:cancel`：協調後取消（`PAID`／`PREPARING → CANCELLING`，必填原因）；所有後台寫入皆寫入 IAM 審計紀錄<br/>- **禁止誤用前台買家端點**：持 `mercato-staff` Token 呼叫 `/api/v1/checkouts` 或 `/api/v1/orders/**` 一律回 `403 FORBIDDEN` |
| **系統排程與內部模組（`payment`、`inventory`、`cart`）** | 內部介面／Outbox & Inbox 事件／背景排程 | **P0 啟用** | - `ordering` 背景排程：執行 15 分鐘付款逾時掃描與 7 天鑑賞期自動完成掃描<br/>- `payment`：透過 `mercato.payment.events.v1` 通知付款確認、明確失敗與退款完成；訂閱 `mercato.payment.commands.v1` 接收退款指令，不訂閱訂單事件<br/>- `inventory`：透過 `inventory.api.CheckoutOrderLookup`（由 `ordering` 實作）反查孤兒預留對應訂單狀態；消費 `mercato.inventory.commands.v1` 執行庫存指令<br/>- `cart`：消費 `mercato.order.events.v1` 執行下單後精準扣減 |
| **賣家角色（`SELLER_OWNER`／`SELLER_STAFF`）** | `mercato-buyer`<br/>`scope_type = SELLER`（`scope_id = seller_id`） | **P2 預留** | 僅可查詢與履約歸屬自身 `seller_id` 之訂單，嚴禁跨賣家存取（越權回 `404`／`403`） |

> **跨帳號隔離與防 IDOR 原則**：前台買家結帳與訂單查詢路徑不接受外部傳入 `buyerId`，一律由已驗證 JWT 之 `subject` 解析 `buyer_id`；若買家帶入非本人之 `orderId` 或對外訂單編號執行查詢、取消或確認收貨，一律回傳 `404 NOT_FOUND`，不透露該筆訂單是否存在。

---

## 三、功能需求（FR）與業務規則（Owner 2027-01-01 拍板定案）

### `ORD-FR-001`：冪等結帳與即時價格防呆比對（P0 實作）

- **需求描述**：買家從購物車勾選全部或部分品項送出結帳時，系統須以買家級別冪等鍵防止重複建單，並於預留庫存前即時向 `catalog` 驗證商品可售性與單價一致性，防範買家在不知情下以異動後的價格成交。
- **業務規則**：
  1. **必要請求內容與輸入檢核**：
     - 結帳端點（`POST /api/v1/checkouts`）**必須**攜帶 `Idempotency-Key` 標頭、商品明細清單（每筆含 `skuId`、`quantity`、預期單價 `expectedPriceMinor`，必填；P0 不收價格版本）以及本次結帳之收件資訊（收件人姓名、手機、地址）。
     - 單筆結帳最多不同 SKU 種類數（預設 `50`）與單一 SKU 購買數量（預設 `1`～`99` 件）與購物車上限一致（可設定）；重複 `skuId`、數量不合法、超限、缺少 `Idempotency-Key` 或收件欄位格式不合法，一律回傳 **`400 INVALID_REQUEST`**。
  2. **買家級別冪等綁定（`buyer_id` + `Idempotency-Key`）**：
     - 以 `(buyer_id, Idempotency-Key)` 唯一綁定一筆結帳作業（`checkout_id`）。請求內容比對採正規化清單（依 `skuId` 排序後比對品項、數量、預期價格與收件快照）。
     - **同鍵同內容重送**：
       - 若前次已固定結案（建單成功，或 `ITEM_UNAVAILABLE`、`PRICE_CHANGED`、`OUT_OF_STOCK` 三種業務拒絕結果），直接回傳原結果，絕不重複預留或重複建單；買家確認最新價格或調整購物車後須換用新的 `Idempotency-Key`。
       - 若同鍵仍在處理中，重複請求最多等待設定時間（預設 5 秒），逾時仍未完成回傳 **`409 CHECKOUT_IN_PROGRESS`**，提示稍後以同鍵重試；若前次處理中當機（超過租約時間如 30 秒），允許同鍵重送安全接手。
       - 非上述固定結果之暫時性錯誤（如 `503`、`500`）允許以同鍵重試。
     - **同鍵不同內容重送**：不同請求內容重用同一個 `Idempotency-Key`，一律拒絕並回傳 **`409 IDEMPOTENCY_KEY_CONFLICT`**（`mercato.md` 與 `p0a-test-plan.md` 已同步為此代碼）。
  3. **嚴格檢查順序與絕不預留原則**：
     - 依「**商品可售性 → 價格防呆比對 → 庫存預留**」順序執行，每次只回報當前階段的錯誤種類，且列出該錯誤類型的**全部異常品項**：
       - **商品不可售**：即時向 `catalog` 批次查詢全部 `skuId`；任一 SKU 不存在、已停售（`INACTIVE`）或所屬商品非上架狀態（`DRAFT`／`INACTIVE`／`ARCHIVED`），直接回傳 **`409 ITEM_UNAVAILABLE`**（列出全部不可購 SKU），**不預留庫存、不建單**。
       - **價格變動防呆**：即時比對買家送出之預期單價與 `catalog` 當前最新價；只要任一 SKU 價格變動，直接回傳 **`409 PRICE_CHANGED`** 並附上所有變價品項之**最新價格**請買家重新確認，**絕不預留庫存、不建單**。
  4. **結帳限流保護**：預設每位買家每分鐘最多 10 次結帳（可設定、可關閉，同 `Idempotency-Key` 僅第一次計次），超過回 `429 RATE_LIMITED`；Redis 限流檢查逾時上限 100 ms，逾時或故障時採 Fail-Open 放行，不阻斷正常結帳。

### `ORD-FR-002`：預留庫存與建單分離交易及失敗補償（P0 實作）

- **需求描述**：明確切分 `inventory` 預留交易與 `ordering` 建單交易，避免跨模組長鎖與分散式交易，並透過即時補償與孤兒掃描兜底確保零遺留庫存佔用。
- **業務規則**：
  1. **分離交易原則**：
     - 通過 `ORD-FR-001` 的商品可售與價格比對後，先在**沒有外層 `ordering` 資料庫交易**的狀態下，計算 `payment_deadline_at` 並呼叫 `inventory.api.reserve(checkoutId, paymentDeadlineAt, lines)`。
     - 任一 SKU 可售庫存不足時，`inventory` 整筆回滾不留任何部分預留，`ordering` 回傳 **`409 OUT_OF_STOCK`** 並一次列出本次結帳**全部缺貨 SKU 與需求數量**（對齊 `docs/design/inventory.md`，不對買家揭露實際可售庫存數量）。
  2. **本地交易原子建單**：
     - 庫存預留成功後，開啟 `mercato_ordering` 本地 ACID 交易，一次性完成：
       1. 更新 `checkout_sessions` 狀態與綁定金額／期限；
       2. 建立訂單主檔（`orders`，初始狀態 `PENDING_PAYMENT`）與明細快照（`order_items`）；
       3. 寫入首筆不可變狀態歷程（`order_status_history`：`NULL → PENDING_PAYMENT`）；
       4. 透過 `OutboxWriter` 寫入 `mercato.order.events.v1`（`mercato.order.created`，每張訂單只寫一筆）事件供下游（如購物車扣減）消費；
       5. 固定保存該 `Idempotency-Key` 之成功結帳結果。
  3. **建單失敗補償與兜底**：
     - 若庫存預留已成功，但後續本地建單交易因資料庫異常或非預期錯誤失敗，`ordering` 須立即觸發補償釋放該 `checkout_id` 預留（呼叫 `inventory.api.release` 或寫出釋放補償）。
     - 一旦補償釋放該 `checkout_id`，同一 `Idempotency-Key` 後續重試時**必須產生新的 `checkout_id`** 再行預留（因舊 `checkout_id` 於 `inventory` 已進入 `RELEASED` 終結或關閉狀態）。
     - 若進程於「預留成功後、建單提交前」當機導致補償未執行，買家在當機租約到期後重送同鍵可接手：結帳工作階段建立未滿 2 分鐘（可設定）即沿用既有預留、價格與期限建單，超過則釋放並換新 `checkout_id` 重新檢查；若買家不再重送，則由 `inventory` 孤兒預留掃描（建立超過 45 分鐘且超過付款期限 30 分鐘）反查 `CheckoutOrderLookup` 確認訂單 `NOT_FOUND` 後自動釋放兜底。

### `ORD-FR-003`：訂單明細快照、收件資訊快照、對外單號與 P0 金額規則（P0 實作）

- **需求描述**：確保每筆成立的訂單皆具備不可竄改的交易憑證內容、對外友善且不洩露營運單量的編號，並完整落實 P0 金額規則與未來擴充欄位。
- **業務規則**：
  1. **雙重訂單識別碼**：
     - **內部主鍵（`order_id`）**：系統內部與資料關聯一律使用前綴加 UUIDv7（`ord_…`，與其他模組一致）。API 路徑一律使用此編號。
     - **對外訂單編號（`order_no`）**：每筆訂單產生全域唯一、人類可讀之對外訂單編號，格式為 **`ORD-YYYYMMDD-XXXXXX`**（日期＋隨機英數，避免連續遞增流水號暴露平台每日訂單量）。前後台清單皆須支援以對外訂單編號完全比對檢索。
  2. **不可變訂單明細快照（`order_items`）**：
     - 建單當下將每筆 SKU 的 `sku_id`、`product_id`、`seller_id`、當下**商品名稱**、**規格屬性快照**、**成交單價（`unit_price_minor`）**、**購買數量**、**品項小計**與**幣別**完整鎖死儲存。
     - 建單完成後，賣家或營運於 `catalog` 修改商品名稱、調價、停售 SKU、下架或封存商品，皆**絕不影響既有訂單之明細顯示與金額**。
  3. **不可變收件資訊快照**：
     - 每次結帳由前端傳入收件人姓名、手機號碼與收件地址，驗證必填與長度格式合法後，下單當下鎖定儲存為該筆訂單不可變更之「收件快照」。
     - 訂單成立後 P0 不提供修改收件資訊功能；買家常用收件地址簿留待 P1。
  4. **P0 金額規則與擴充欄位保留**：
     - 幣別僅限台幣（`currency = 'TWD'`），所有金額欄位一律以整數最小貨幣單位（`*Minor`，依 ISO 4217 台幣 1 元 = `100`，P0 金額須為 `100` 之倍數）儲存與傳輸，並防範整數溢位。
     - P0 固定免運（**`shipping_fee_minor = 0`**）、無優惠券／折扣（**`discount_amount_minor = 0`**），因此 `total_amount_minor = subtotal_minor`（等於全部明細 `unit_price_minor × quantity` 之總和）。
     - 訂單資料表與對外 API 仍須完整保留 **`subtotal`、`shipping_fee`、`discount_amount`、`total_amount`**（以及 `checkout_id`、`seller_id`、`currency`）欄位，確保 P1／P2 導入運費、優惠券與多賣家拆單時契約平滑相容。

### `ORD-FR-004`：15 分鐘固定付款期限與逾時掃描（P0 實作）

- **需求描述**：透過固定不可變更的付款期限控制庫存鎖定時間，同時允許買家在付款失敗後於期限內換卡重試，並以排程自動釋放逾期未付款訂單。
- **業務規則**：
  1. **固定付款期限**：建單當下以應用層注入之 `Clock` 計算並寫入 **`payment_deadline_at = created_at + 15 分鐘`**（預設 15 分鐘，系統可設定參數），**寫入後永不變更**。
  2. **付款明確失敗之重試規則（對齊 `ADR-0005` 案例 R1、R2）**：
     - 當金流回報付款明確失敗（例如刷卡被拒、餘額不足）時，訂單維持 **`PENDING_PAYMENT`** 且保留庫存預留（`HELD`），讓買家可在原 `payment_deadline_at` 內換卡重試。
     - **重試絕不延長期限**：超過 `payment_deadline_at` 才發起的新付款請求直接拒絕，不向金流商發起扣款；遲到的舊卡失敗通知不得倒退已進入 `PAID` 或其他狀態的訂單。
  3. **金流結果不明處理**：若金流呼叫逾時導致結果不明，期限內維持 `PENDING_PAYMENT` 並由 `payment` 主動查單，單次逾時不可判定失敗或釋放庫存；超過 `payment_deadline_at` 仍不明者，由逾時掃描照常轉 `EXPIRED` 並釋放庫存，同時持續查單（若後續查出成功則依 `ORD-FR-005` 處理）。
  4. **逾時自動取消掃描**：
     - 背景排程定期查詢 `status = 'PENDING_PAYMENT' AND payment_deadline_at <= :now`（`:now` 由注入 `Clock` 傳入，嚴禁 SQL `NOW()`）。
     - 逐筆開啟本地交易執行狀態 CAS（`WHERE order_id = :id AND status = 'PENDING_PAYMENT'`）轉為 **`EXPIRED`**，並於**同一交易內**寫入不可變 `order_status_history`（操作者 `SYSTEM`）與 Outbox 指令 **`mercato.inventory.release_reservation`**。
     - 若 CAS 受影響列數為 `0`（例如同時已被付款確認轉 `PAID` 或被買家取消轉 `CANCELLED`），安全略過且不發出 `Release` 指令。

### `ORD-FR-005`：付款確認仲裁、防雙重付款與 30 分鐘寬限期恢復（P0 實作）

- **需求描述**：完整落實 [`ADR-0005`](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md) 之付款確認仲裁規則，確保雙重付款自動退多付、逾時與付款併發結果唯一確定，以及恢復途中當機仍能冪等收斂。
- **業務規則**：
  1. **一次結帳僅允許一筆有效付款（`settled_payment_id`）**：
     - 付款裁決成立、訂單轉 `PAID` 的同一交易，以條件式原子更新鎖定 `checkout_sessions.settled_payment_id`（`WHERE checkout_id = :id AND settled_payment_id IS NULL`）。因逾寬限期、缺貨或已取消而退款的付款不寫入此欄位，寬限期內的另一筆付款仍可成立。
     - 每個 `paymentId` 只裁決一次並保存結果；同一 `paymentId` 再次通知（即使事件編號不同）冪等略過，不重新判斷。
     - 已有其他有效付款時，屬**同結帳重複付款**，立即為多付的該筆 `paymentId` 觸發全額自動退款，原訂單不受影響。
  2. **不可變首次確認時間（`first_confirmed_at`）**：
     - 由 `payment` 在首次確認付款成功當下，以應用層注入之 `Clock` 寫入 `first_confirmed_at` 並永久鎖定，隨事件交給 `ordering`（`ordering` 只存不改）——**絕不使用金流商回傳時間（防時鐘偏移），亦不使用後續重試當下的牆上時鐘**。
  3. **30 分鐘寬限期仲裁矩陣**（以 `first_confirmed_at` 對照 `payment_deadline_at`，寬限期預設 30 分鐘）：
     - **情況 A（`first_confirmed_at <= payment_deadline_at + 30m`，訂單仍為 `PENDING_PAYMENT`）**：
       單一本地交易 CAS 轉 **`PAID`**，同交易寫入 `order_status_history` 與 Outbox 指令 **`mercato.inventory.commit_reservation`**。
     - **情況 B（`first_confirmed_at <= payment_deadline_at + 30m`，訂單已為 `EXPIRED`；含期限內付款但逾時排程搶先跑完）**：
       在同一個本地交易內呼叫 `inventory.api.reacquire(checkoutId)`（即 `ADR-0005` 之顯式冪等指令 `ReReserveAndCommit`），與裁決及訂單狀態一起提交或一起回滾：
       - 若 `inventory` 回報成功（原 `HELD` 直接轉 `COMMITTED`、原 `RELEASED` 條件重扣成功轉 `COMMITTED`、或已為 `COMMITTED` 冪等成功），於同交易 CAS 將訂單由 `EXPIRED` 轉 **`PAID`** 並寫入狀態歷程。
       - 若 `inventory` 回報缺貨（`OUT_OF_STOCK`，庫存已被其他買家買走）或遭拒絕，訂單維持 **`EXPIRED`** 並自動觸發全額退款。
       - *恢復途中當機防呆*：若於 `reacquire` 成功後、更新訂單為 `PAID` 前當機，整筆交易回滾，重啟後重送同一事件；即便牆上時鐘已超過寬限期，仍須依據不可變之 `first_confirmed_at` 走本路徑轉 `PAID`，絕不誤發退款。
     - **情況 C（`first_confirmed_at > payment_deadline_at + 30m`）**：
       一律觸發全額自動退款、絕不轉 `PAID`；若訂單此時仍為 `PENDING_PAYMENT`，同交易 CAS 轉 **`EXPIRED`** 並送出 `mercato.inventory.release_reservation`。
     - **情況 D（訂單已為 `CANCELLING` 或 `CANCELLED`）**：
       不論 `first_confirmed_at` 早晚，一律觸發全額自動退款，不改變訂單取消狀態。

### `ORD-FR-006`：買家與後台取消訂單及「取消撞出貨」CAS 仲裁（P0 實作）

- **需求描述**：明確規範各訂單狀態下買家自助取消與後台協調取消的權限、必填原因、庫存回補／退款聯動，以及取消與出貨同時抵達時的單一資料庫仲裁規則。
- **業務規則**：
  1. **待付款取消（`PENDING_PAYMENT → CANCELLED`）**：
     - 買家可隨時自助取消本人 `PENDING_PAYMENT` 訂單，**必填取消原因**（與已付款的取消規則相同，避免付款與取消同時發生時因缺原因而失敗）。
     - 單一本地交易執行 CAS（`WHERE order_id = :id AND status = 'PENDING_PAYMENT'`）立刻轉 **`CANCELLED`**，同交易寫入 `order_status_history` 與 Outbox 指令 **`mercato.inventory.release_reservation`**，無需退款。
  2. **出貨前已付款／備貨中取消（`PAID`／`PREPARING → CANCELLING → CANCELLED`）**：
     - **買家自助取消**：訂單處於 **`PAID`** 或 **`PREPARING`**（尚未出貨）時，**買家皆可自助取消，且必填取消原因**（去除前後空白後 5 至 500 個 Unicode 字元）。
     - **後台營運取消**：具 `order:cancel` 權限之營運人員（`OPS_ADMIN`／`SUPER_ADMIN`）亦可於與買家協調後對 `PAID` 或 `PREPARING` 訂單執行取消，**必填取消原因並寫入 IAM 審計紀錄**。此原因與員工身分不回給買家。
     - **不可逆 `CANCELLING` 與回補／退款聯動**：
       - 一旦取消 CAS 成功，訂單立刻轉入不可逆狀態 **`CANCELLING`**，並於**同一本地交易內**寫入 `order_status_history`（記錄操作者與取消原因）、寫出 Outbox 指令 **`mercato.inventory.cancel_restock`** 回補庫存，以及寫出全額退款指令 `mercato.payment.request_refund`（Topic `mercato.payment.commands.v1`）給 `payment`。
       - 退款擁有獨立生命週期：該訂單的有效付款（`settled_payment_id`）全額退款成功後，由 `payment` 事件通知 `ordering` 將訂單由 `CANCELLING` 經 CAS 推進至 **`CANCELLED`** 並寫入歷程（多付款項的退款完成不推進訂單）；若退款持續失敗（首次呼叫加最多 5 次自動重試皆失敗），退款轉 `MANUAL_REVIEW` 並告警，訂單維持 `CANCELLING` 直至人工對帳結案後再推進至 `CANCELLED`。
  3. **取消撞出貨 CAS 仲裁（`PREPARING` 競態）**：
     - 當買家／後台取消（`PREPARING → CANCELLING`）與後台出貨（`PREPARING → SHIPPED`）同時抵達時，兩者於 `mercato_ordering.orders` 競爭同一列之行級 CAS（`WHERE order_id = :id AND status = 'PREPARING'`）。
     - PostgreSQL 保證必然恰好一方影響 1 列勝出、另一方影響 0 列失敗：
       - 若**出貨勝出**：訂單轉為 `SHIPPED`，取消請求重新讀得 `SHIPPED` 後回傳 **`409 INVALID_STATUS_TRANSITION`**，絕不回補庫存或觸發退款。
       - 若**取消勝出**：訂單轉為 `CANCELLING`，出貨請求重新讀得 `CANCELLING` 後回傳 **`409 INVALID_STATUS_TRANSITION`**，阻斷出貨。
  4. **出貨後不可取消**：訂單一旦進入 **`SHIPPED`、`DELIVERED`、`COMPLETED`**（或已為 `EXPIRED`），P0 一律拒絕取消並回傳 **`409 INVALID_STATUS_TRANSITION`**（退換貨與部分退款留待 P2）。已為 `CANCELLING` 或 `CANCELLED` 時視為重複操作，回 `200` 與現況，不寫歷程。

### `ORD-FR-007`：後台履約管理（接單、出貨、標記送達）與不可變狀態歷程（P0 實作）

- **需求描述**：提供後台營運完整的 P0 履約狀態推進流程，並以嚴格狀態轉換表與不可變狀態歷程確保每一步流轉皆合法且可稽核。
- **業務規則**：
  1. **後台履約操作**：具 `order:ship` 權限之員工（`OPS_ADMIN`／`SUPER_ADMIN`）可依序執行：
     - **接單（`PAID → PREPARING`）**：確認可備貨，將訂單由 `PAID` 經 CAS 推進至 `PREPARING`。
     - **出貨（`PREPARING → SHIPPED`）**：**必填物流商名稱（`carrier`）與追蹤單號（`trackingNumber`）**，檢核格式合法後以單一交易 CAS 推進至 `SHIPPED` 並寫入出貨紀錄與出貨時間（`shipped_at`）。
     - **手動標記送達（`SHIPPED → DELIVERED`）**：P0 由營運於確認包裹簽收後手動標記送達，以 CAS 推進至 `DELIVERED` 並寫入送達時間（`delivered_at`）；P1／P2 可無縫替換為物流商 Webhook 驅動。
  2. **嚴格合法狀態轉換與非法嘗試留痕**：
     - 所有訂單狀態轉換一律經過統一狀態機服務與 [`mercato.md`](../mercato.md) 第六節合法轉換表；任何不在表內之轉換（如 `PENDING_PAYMENT → SHIPPED`、`PAID → DELIVERED`、`CANCELLED → PREPARING`）一律回傳 **`409 INVALID_STATUS_TRANSITION`**，並以**獨立交易**留下拒絕紀錄（後台操作同時寫入 IAM `DENIED` 審計）。
     - 若請求目標狀態與訂單目前狀態相同，依既有規範視為重複操作（冪等或非違規），回 `200` 與現況，不寫歷程、不記錄為非法轉換。出貨重送時物流商與單號都相同才算重複，不同則回 `409 INVALID_STATUS_TRANSITION`；P0 不支援修改單號。
  3. **不可變訂單狀態歷程（`order_status_history`）**：
     - 建單與每次成功狀態轉換必須於**同一個本地資料庫交易內**新增一筆不可變狀態歷程紀錄（至少包含 `order_id`、`from_status`、`to_status`、`actor_type`、`actor_id`、`reason`／備註、`correlation_id`、`occurred_at`）。
     - 歷程表為 Append-only，供買家詳情頁與後台詳情頁追蹤完整時間軸並支撐稽核對帳。

### `ORD-FR-008`：7 天鑑賞期自動完成與買家提前確認收貨（P0 實作）

- **需求描述**：明確定義訂單由送達進入最終完成的雙重結案路徑，兼顧買家主動收貨確認與逾鑑賞期自動結案。
- **業務規則**：
  1. **買家主動確認收貨（`DELIVERED → COMPLETED`）**：
     - 買家（權限點 `order:own:confirm_receipt`）對本人處於 **`DELIVERED`** 狀態的訂單可隨時按下「確認收貨」，系統以單一本地交易 CAS 立刻推進至 **`COMPLETED`**，寫入 `completed_at` 與 `order_status_history`（操作者為該 `buyer_id`）。
     - 若訂單非 `DELIVERED` 狀態（且非已 `COMPLETED`），回傳 `409 INVALID_STATUS_TRANSITION`；若已為 `COMPLETED`，重送確認收貨採冪等處理（不重複寫入歷程）。
  2. **7 天鑑賞期背景自動完成（`DELIVERED → COMPLETED`）**：
     - 自 `delivered_at` 起算滿 **7 天**（系統可設定參數，預設 `7 days`，測試時透過注入 `Clock` 推進時間驗證，**禁止使用 `Thread.sleep` 或 SQL `NOW()`**），背景排程掃描 `status = 'DELIVERED' AND delivered_at <= :now - :autoCompleteDuration`。
     - 逐筆以單一本地交易 CAS 轉為 **`COMPLETED`** 並寫入 `completed_at` 與 `order_status_history`（操作者為 `SYSTEM`，註記鑑賞期滿自動完成）。
  3. **雙路徑併發安全**：若買家恰好在自動完成排程執行當毫秒按下確認收貨，由 `WHERE status = 'DELIVERED'` CAS 保證僅一方生效並只寫入一筆歷程。

### `ORD-FR-009`：買家與後台查詢、對外單號檢索、個資遮罩與 IAM 審計（P0 實作）

- **需求描述**：提供買家與後台營運完整且安全的訂單查詢能力，在滿足出貨作業需求的前提下落實收件個資最小揭露與全量管理審計。
- **業務規則**：
  1. **買家端查詢（`ROLE_BUYER`）**：
     - **訂單列表（`GET /api/v1/orders`）**：僅回傳本人訂單，預設依建單時間由新到舊排序，採游標分頁（參數 `size` 預設 `20`、上限 `100`，超過回 `400`），支援依狀態與對外訂單編號（`orderNo`）篩選。
     - **訂單詳情（`GET /api/v1/orders/{orderId}`）**：回傳完整訂單明細快照、金額明細、本人收件資訊快照、物流商與追蹤單號、付款期限與狀態歷程；存取他人訂單回 `404 NOT_FOUND`。
  2. **後台端查詢與 PII 個資遮罩（`order:read`）**：
     - **後台訂單列表（`GET /api/v1/admin/orders`）**：支援依對外訂單編號、訂單狀態、建單時間區間等篩選與游標分頁。**列表回應一律遮罩收件人姓名與手機**（例如姓名遮罩為 `王○明`、手機遮罩為 `0912-***-678`），且**完全不回傳／不顯示收件地址**。
     - **後台單筆訂單詳情（`GET /api/v1/admin/orders/{orderId}`）**：僅具 `order:read` 權限之員工進入單筆詳情頁時，始回傳完整收件人姓名、手機號碼與收件地址以供核對與出貨打包作業（並搭配 `Cache-Control: no-store` 防快取殘留）。
  3. **IAM 審計與零明文 PII 日誌**：
     - 所有後台寫入操作——包含**接單（`PAID → PREPARING`）、出貨（`PREPARING → SHIPPED`）、標記送達（`SHIPPED → DELIVERED`）、後台取消（`PAID`／`PREPARING → CANCELLING`）**——皆須透過 `iam.api` 寫入不可竄改之 IAM 審計紀錄（寫入成功與主交易同交易提交；業務拒絕 `404`／`409` 以獨立交易寫入 `DENIED` 審計）。
     - **零明文 PII 防護**：應用程式日誌（含錯誤堆疊、請求／回應除錯日誌）、Outbox 事件與 IAM 審計明細（`before`／`after`／`metadata`）**嚴禁記錄收件人明文手機與明文地址**。

### `ORD-FR-010`：`CheckoutOrderLookup` 實作與購物車精準扣減聯動（P0 實作）

- **需求描述**：明確訂定 `ordering` 與 `inventory`（孤兒預留反查）及 `cart`（下單後精準扣減）之間的跨模組協作契約與故障隔離邊界。
- **業務規則**：
  1. **實作 `inventory.api.CheckoutOrderLookup`（依賴反轉，對齊 [`ADR-0005`](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md) 與 [`docs/design/inventory.md`](../design/inventory.md) 第 4.4 節）**：
     - 介面 `CheckoutOrderLookup` 定義於 `inventory.api`，由 `ordering` 實作，維持單向編譯依賴 `ordering → inventory`（零循環依賴）。
     - 支援批次依 `Collection<String> checkoutIds` 查詢對應訂單真實狀態並映射為 `CheckoutOrderState`：
       - `PENDING_PAYMENT` → `PENDING_PAYMENT`
       - `PAID`、`PREPARING`、`SHIPPED`、`DELIVERED`、`COMPLETED` → `PAID`
       - `CANCELLING` → `CANCELLING`
       - `CANCELLED` → `CANCELLED`
       - `EXPIRED` → `EXPIRED`
       - 確認無對應訂單紀錄 → 明確回傳 **`NOT_FOUND`**
     - 若資料庫查詢失敗或發生任何非預期例外，**必須拋出例外，絕不可靜默吞錯或回傳 `NOT_FOUND`**，確保 `inventory` 孤兒掃描採 Fail-Safe 跳過而不誤放已付款庫存。
  2. **購物車精準扣減聯動（對齊 [`docs/cart/prd-srs.md`](../cart/prd-srs.md) `CART-FR-006`）**：
     - 訂單成立並提交本地交易時，於同一交易寫入 `mercato.order.events.v1`（`mercato.order.created`，每張訂單只寫一筆）事件，攜帶 `customerId`（值等於買家 Token 的 `sub`）、`orderId`、`checkoutId` 與本次購買之 `(skuId, quantity)` 清單。
     - 由 `cart` 消費該事件（搭配 `InboxGuard` 去重確保每筆訂單僅扣減一次），呼叫精準扣減邏輯按實際購買數量扣除（不整車清空、保留未勾選品項與結帳期間他裝置新加入之品項／數量）。
     - **故障完全隔離**：購物車扣減失敗**絕不回滾已成立之訂單與庫存預留**；因事件走獨立 Topic（`mercato.order.events.v1`），其失敗與重試亦不會阻塞庫存指令 Topic（`mercato.inventory.commands.v1`），重試耗盡後轉 `FAILED` 觸發告警並由營運人工重送補償。

---

## 四、非功能需求（NFR）

### `ORD-NFR-001`：併發仲裁正確性與不變量 I1–I7

1. **單一仲裁點與嚴格不變量**：所有訂單狀態變更皆走單一本地交易 CAS＋同交易寫 Outbox，確保 [`p0a-test-plan.md`](../p0a-test-plan.md) 全部核心不變量於任何併發與故障收斂後恆成立：
   - **I1**：`available_qty >= 0`、`reserved_qty >= 0`
   - **I2**：`reserved_qty` 等於所有 `HELD` 預留數量總和
   - **I3**：`available + reserved + COMMITTED 數量` 等於初始庫存加後台調整
   - **I4**：每個 `checkout_id` 最多一筆有效付款，其餘成功付款各有且僅有一筆退款
   - **I5**：實收金額等於有效訂單金額加應退金額（含轉人工處理）
   - **I6**：訂單歷程僅含合法狀態轉換，非法嘗試一律拒絕並留紀錄
   - **I7**：流程收斂後無卡住之 Outbox 事件，重送不改變最終結果
   - （並涵蓋第二批延伸不變量 **I8–I10**：同買家同 `Idempotency-Key` 最多一筆訂單、訂單總額為各明細單價乘數量總和且為 100 倍數、訂單現態與最後一筆歷程一致且前後相接）
2. **CI 確定性驗證門檻**：P0a 16 項失敗情境（特別是情境 1–4、7–11、A、B、C）與付款重試案例 R1／R2 須納入 CI 自動化測試並達成**連續 20 次全數通過**。

### `ORD-NFR-002`：冪等性、重試安全與限流保護

1. **全鏈路冪等**：結帳建立以 `(buyer_id, Idempotency-Key)` 冪等、付款鎖定以 `settled_payment_id` 冪等、事件發布與消費以 `OutboxWriter`／`InboxGuard` 冪等、庫存恢復以 `reacquire(checkoutId)` 冪等，確保網路重送、Webhook 重複投遞或進程重啟皆不產生重複訂單、重複扣庫或重複退款。
2. **短交易與連線池保護**：`ordering` 資料庫交易內嚴禁執行外部 HTTP／金流網路呼叫或跨模組 `inventory.reserve` 呼叫；資料庫寫入交易配置合理鎖逾時與語句逾時，避免熱點商品或高併發搶購拖垮連線池。
3. **限流與降級**：結帳 API 具備買家級別限流（預設每分鐘 10 次，同 `Idempotency-Key` 僅第一次計次），Redis 逾時上限 100 ms，逾時或斷線時採 Fail-Open 放行並記錄告警。

### `ORD-NFR-003`：可注入 `Clock` 與禁止業務 SQL `NOW()`

1. **統一應用層時間注入**：所有時間戳與到期條件——包含 `created_at`、`updated_at`、`payment_deadline_at`（`+15m`）、`first_confirmed_at` 與 30 分鐘寬限期判斷、`delivered_at` 與 7 天鑑賞期自動完成、狀態歷程 `occurred_at`、以及 Outbox `next_retry_at`——**一律由應用層注入之 `java.time.Clock` 產生並以參數傳入**（資料庫統一存 UTC `TIMESTAMPTZ`）。
2. **嚴禁 SQL 時間函數**：所有業務查詢與更新 SQL **嚴禁使用 `NOW()`、`CURRENT_TIMESTAMP` 或資料庫時間欄位預設值**，確保整合測試可透過可控 `Clock` 精確驗證 15 分鐘、30 分鐘、30 分鐘 + 1 ms 與 7 天邊界，零 `Thread.sleep` 依賴。

### `ORD-NFR-004`：可觀測性與零明文 PII 防護

1. **分散式追蹤串聯**：所有結帳、查詢、排程與事件處理皆須透傳 `correlationId` 與 W3C `traceparent` 至 OpenTelemetry 與 Grafana LGTM（Prometheus／Mimir、Loki、Tempo），並於結構化日誌與 Trace Attributes 關聯 `checkout_id`、`order_id`、`order_no` 以利跨模組排錯。
2. **低基數指標規範**：Prometheus 指標標籤嚴禁放入高基數識別碼（如 `buyerId`、`orderId`、`checkoutId`、`orderNo`、`skuId`），僅允許狀態轉換結果、拒絕原因、錯誤碼等有限維度。
3. **關鍵監控告警**：涵蓋結帳延遲與 5xx 比率、逾時掃描與 7 天自動完成排程執行健康度、非法狀態轉換拒絕次數、Outbox 事件轉 `FAILED` 次數、以及寬限期 `reacquire` 缺貨觸發退款次數。
4. **嚴格零明文 PII 守門**：應用程式日誌、例外訊息、追蹤標籤與 IAM 審計明細嚴禁輸出收件人明文手機與地址，並於測試階段納入日誌／審計內容斷言驗證。

### `ORD-NFR-005`：資料隔離與 P1／P2 擴充性

1. **Schema-per-Module 硬隔離**：`ordering` 獨佔 `mercato_ordering` Schema；嚴禁建立指向 `mercato_iam`、`mercato_catalog`、`mercato_cart`、`mercato_inventory` 或 `mercato_payment` 的外鍵，亦禁止跨 Schema `JOIN` 或共用 Entity。
2. **CI 自動守門**：所有跨模組依賴規則（含 `ordering → inventory` 單向相依、`noCyclesBetweenDomainModules`）由 `arch-tests/`（ArchUnit＋Spring Modulith）於 CI 強制把關。
3. **P1／P2 擴充預留**：
   - `checkout_sessions` 與 `orders` 採 `1 : N` 設計（P0 為 `1 : 1` 單一自營賣家），每張訂單與明細皆持久化 `checkout_id` 與 `seller_id`，使 P2 導入多賣家拆單時無須打掉重練。
   - 保留 `subtotal_minor`、`shipping_fee_minor`、`discount_amount_minor`、`total_amount_minor` 與 `currency` 欄位，使 P1／P2 導入運費、優惠券與多幣別時維持 API 向下相容。

---

## 五、UML 圖表（Mermaid）

### 5.1 Use Case 圖：角色、排程與跨模組互動

```mermaid
flowchart LR
    subgraph ACTORS["外部角色與背景排程"]
        BUYER(["已登入買家 ROLE_BUYER"])
        STAFF(["後台營運 OPS_ADMIN / SUPER_ADMIN"])
        SCHED_EXP(["排程：15 分鐘付款逾時掃描"])
        SCHED_COMP(["排程：7 天鑑賞期自動完成"])
    end

    subgraph ORD_SYS["模組五：結帳與訂單 ordering - mercato_ordering"]
        UC_CHK(("冪等結帳與價格防呆 POST /api/v1/checkouts"))
        UC_B_QRY(("買家查詢本人訂單與單號檢索"))
        UC_B_CAN(("買家取消訂單 - 待付款 / 已付款 / 備貨中"))
        UC_B_RCV(("買家提前確認收貨 DELIVERED to COMPLETED"))
        UC_A_QRY(("後台訂單列表遮罩查詢與詳情檢視"))
        UC_A_FUL(("後台履約：接單 / 出貨填單號 / 標記送達"))
        UC_A_CAN(("後台協調取消訂單 PAID / PREPARING"))
        UC_PAY_ARB(("付款確認仲裁與 30 分鐘寬限期恢復"))
        UC_EXP(("逾時取消轉 EXPIRED 並發 Release"))
        UC_COMP(("送達滿 7 天自動轉 COMPLETED"))
        UC_LOOKUP(("實作 CheckoutOrderLookup 供孤兒反查"))
    end

    subgraph DEPS["跨模組協作邊界"]
        CATALOG(["模組 catalog - 即時可售性與價格比對"])
        INVENTORY(["模組 inventory - 預留 / 重扣 / 指令消費 / 孤兒掃描"])
        CART(["模組 cart - 消費建單事件精準扣減"])
        PAYMENT(["模組 payment - 付款通知 / 退款觸發與結案"])
        IAM(["模組 iam - 權限查核與管理審計紀錄"])
    end

    BUYER --> UC_CHK
    BUYER --> UC_B_QRY
    BUYER --> UC_B_CAN
    BUYER --> UC_B_RCV

    STAFF --> UC_A_QRY
    STAFF --> UC_A_FUL
    STAFF --> UC_A_CAN

    SCHED_EXP --> UC_EXP
    SCHED_COMP --> UC_COMP

    UC_CHK --> CATALOG
    UC_CHK --> INVENTORY
    UC_CHK -. "mercato.order.events.v1" .-> CART

    PAYMENT -. "mercato.payment.events.v1" .-> UC_PAY_ARB
    UC_PAY_ARB --> INVENTORY
    UC_PAY_ARB -. "mercato.payment.commands.v1 退款" .-> PAYMENT
    UC_B_CAN -. "Release / CancelRestock" .-> INVENTORY
    UC_B_CAN -. "全額退款" .-> PAYMENT
    UC_A_CAN -. "CancelRestock" .-> INVENTORY
    UC_A_CAN -. "全額退款" .-> PAYMENT
    UC_EXP -. "Release" .-> INVENTORY

    UC_A_QRY --> IAM
    UC_A_FUL --> IAM
    UC_A_CAN --> IAM

    INVENTORY --> UC_LOOKUP
```

### 5.2 State Diagram：訂單完整狀態機（含 30 分鐘寬限期恢復路徑）

```mermaid
stateDiagram-v2
    [*] --> PENDING_PAYMENT : 結帳建單成功 [鎖定明細與收件快照, payment_deadline_at = created_at + 15m]

    PENDING_PAYMENT --> PENDING_PAYMENT : 付款明確失敗 [保留預留, 原 15m 期限內可換卡重試不延時]
    PENDING_PAYMENT --> PAID : 付款確認成功 [first_confirmed_at <= deadline + 30m, 同交易發 Commit]
    PENDING_PAYMENT --> EXPIRED : 逾 15m 付款期限掃描 [CAS, 同交易發 Release]
    PENDING_PAYMENT --> CANCELLED : 買家自助取消 [必填原因, CAS, 同交易發 Release]

    EXPIRED --> PAID : 30m 寬限期內晚到付款恢復 [first_confirmed_at <= deadline + 30m 且 reacquire 成功]
    EXPIRED --> EXPIRED : 寬限期內 reacquire 缺貨或逾 30m 寬限期 [維持 EXPIRED, 觸發全額自動退款]

    PAID --> PREPARING : 後台營運接單 [CAS + IAM 審計]
    PAID --> CANCELLING : 買家自助或後台協調取消 [必填原因, 不可逆, 同交易發 CancelRestock 與全額退款]

    PREPARING --> SHIPPED : 後台營運出貨 [CAS 贏過取消, 必填物流商與追蹤單號 + IAM 審計]
    PREPARING --> CANCELLING : 買家自助或後台協調取消 [CAS 贏過出貨, 必填原因, 不可逆, 同交易發 CancelRestock 與全額退款]

    CANCELLING --> CANCELLING : 退款失敗重試中或轉 MANUAL_REVIEW 人工對帳 [維持取消中]
    CANCELLING --> CANCELLED : 全額退款完成 [自動或人工結案]

    SHIPPED --> DELIVERED : 後台手動標記送達 [P1/P2 可改物流 Webhook, 記錄 delivered_at + IAM 審計]

    DELIVERED --> COMPLETED : 買家提前確認收貨 或 送達滿 7 天排程自動完成 [CAS]

    CANCELLED --> [*]
    COMPLETED --> [*]

    note right of PREPARING
        取消撞出貨 CAS 仲裁：
        PREPARING -> CANCELLING 與 PREPARING -> SHIPPED
        於單一資料庫交易競爭 WHERE status = PREPARING，
        僅有一方勝出，敗方回 409 INVALID_STATUS_TRANSITION。
    end note

    note right of EXPIRED
        所有狀態變更皆於同交易寫入不可變 order_status_history。
        SHIPPED 之後 P0 一律不可取消（退換貨與部分退款留 P2）。
    end note
```

### 5.3 Sequence Diagram：結帳分離交易與付款／逾時／取消 CAS 仲裁

```mermaid
sequenceDiagram
    autonumber
    participant Buyer as 買家前端
    participant Staff as 後台營運
    participant Ord as 模組 ordering
    participant Cat as 模組 catalog
    participant Inv as 模組 inventory
    participant Outbox as Outbox / Relay
    participant Cart as 模組 cart
    participant Pay as 模組 payment

    Note over Buyer,Cart: 階段一：冪等結帳、價格防呆與預留／建單分離交易
    Buyer->>Ord: POST /api/v1/checkouts (Idempotency-Key, items+expectedPrice, 收件快照)
    Ord->>Ord: 驗證上限(50 SKU / 99 件)、查冪等鍵、限流，再綁定 (buyer_id, Idempotency-Key)
    Ord->>Cat: 批次即時查詢 SKU 上架狀態與最新單價
    alt 任一商品不可售或價格已變動
        Ord-->>Buyer: 409 ITEM_UNAVAILABLE 或 409 PRICE_CHANGED（附最新價，絕不預留庫存）
    else 商品可售且價格一致
        Note over Ord,Inv: 外層無訂單交易，分離呼叫預留庫存
        Ord->>Inv: reserve(checkoutId, paymentDeadlineAt, lines)
        alt 任一 SKU 缺貨
            Inv-->>Ord: OUT_OF_STOCK（全部缺貨 SKU）
            Ord-->>Buyer: 409 OUT_OF_STOCK（不留部分預留）
        else 預留成功（HELD）
            Ord->>Ord: 開啟本地交易：建單(PENDING_PAYMENT) + 明細與收件快照 + 狀態歷程
            Ord->>Outbox: 同交易寫入 mercato.order.created
            alt 建單本地交易失敗
                Ord->>Inv: 補償釋放 release(checkoutId)（漏掉者由孤兒掃描反查兜底）
                Ord-->>Buyer: 500 / 503（同鍵重試須換新 checkout_id）
            else 建單提交成功
                Ord-->>Buyer: 201 Created（orderId, orderNo, paymentDeadlineAt）
                Outbox-->>Cart: 非同步消費精準扣減已購數量（失敗不回滾訂單）
            end
        end
    end

    Note over Ord,Pay: 階段二：付款確認 vs 15 分鐘逾時掃描 CAS 仲裁與 30 分鐘寬限期恢復
    par 付款確認抵達
        Pay->>Ord: 付款成功事件（paymentId 與不可變 first_confirmed_at）
        Ord->>Ord: 本地交易：裁決、鎖定 settled_payment_id、CAS PENDING_PAYMENT -> PAID
    and 15 分鐘逾時排程觸發
        Ord->>Ord: 本地交易 CAS: PENDING_PAYMENT -> EXPIRED
    end
    alt 付款 CAS 勝出
        Ord->>Outbox: 同交易寫入 mercato.inventory.commit_reservation
        Outbox-->>Inv: Commit（HELD -> COMMITTED）
    else 逾時 CAS 勝出，但 first_confirmed_at 在 30m 寬限期內
        Ord->>Outbox: 逾時交易寫入 mercato.inventory.release_reservation
        Ord->>Inv: 同一交易內呼叫 reacquire(checkoutId)
        alt reacquire 成功
            Ord->>Ord: 同交易 CAS: EXPIRED -> PAID + 狀態歷程
        else reacquire 缺貨（已被買走）
            Ord->>Outbox: 維持 EXPIRED，同交易寫入 mercato.payment.request_refund
            Outbox-->>Pay: 全額自動退款
        end
    end

    Note over Buyer,Staff: 階段三：PREPARING 狀態下「買家取消撞後台出貨」CAS 仲裁
    par 買家自助取消（必填原因）
        Buyer->>Ord: POST /api/v1/orders/{orderId}/cancel
        Ord->>Ord: 本地交易 CAS: WHERE status = PREPARING SET status = CANCELLING
    and 後台營運出貨（填物流單號）
        Staff->>Ord: POST /api/v1/admin/orders/{orderId}/ship
        Ord->>Ord: 本地交易 CAS: WHERE status = PREPARING SET status = SHIPPED
    end
    alt 出貨 CAS 勝出
        Ord-->>Staff: 200 OK（SHIPPED + IAM 審計）
        Ord-->>Buyer: 409 INVALID_STATUS_TRANSITION（不可取消、不退款）
    else 取消 CAS 勝出
        Ord->>Outbox: 同交易寫入 mercato.inventory.cancel_restock 與 mercato.payment.request_refund
        Ord-->>Buyer: 200 OK（CANCELLING，退款完成後轉 CANCELLED）
        Ord-->>Staff: 409 INVALID_STATUS_TRANSITION（阻斷出貨 + IAM DENIED 審計）
    end
```

---

## 六、既有資產盤點與跨模組相依清單

### 6.1 `main` 上 `mercato-core/modules/ordering` 既有檔案骨架盤點

截至 2027-01-01（`origin/main`），模組五 `ordering` 僅具備專案初期建立之最小 Maven 模組與 Schema 骨架，**尚無任何業務資料表、實體程式碼、設計文件、OpenAPI 契約或擱置 PR**：

| 資產項目 | 檔案位置 | 現況摘要 |
| :--- | :--- | :--- |
| **Maven 模組設定** | `mercato-core/modules/ordering/pom.xml` | 僅相依 `mercato-event-envelope` 與 `spring-modulith-api`，尚未加入 `catalog`／`inventory`／`iam`／`outbox-core`／jOOQ 依賴 |
| **Schema 初始化** | `mercato-core/modules/ordering/src/main/resources/db/migration/ordering/V1__init_schema.sql` | 僅含 `CREATE SCHEMA IF NOT EXISTS mercato_ordering;`，尚未建立 `checkout_sessions`、`orders`、`order_items`、`order_status_history` 等資料表（待 SA/SD 規劃 `V2+`） |
| **模組套件與佔位介面** | `modules/ordering/.../package-info.java`<br/>`modules/ordering/.../api/package-info.java`<br/>`modules/ordering/.../api/OrderingModuleApi.java`<br/>`modules/ordering/.../internal/OrderingModuleInternal.java` | 僅為空介面與空實作類別佔位檔，無任何業務方法或控制器 |
| **設計與契約文件** | `docs/design/`、`docs/api/` | 設計已完成（[`docs/design/ordering.md`](../design/ordering.md)）；尚無 `ordering` OpenAPI 契約檔；架構決策已具備 [`ADR-0005`](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md) 作為上層約束 |

### 6.2 跨模組相依清單（遵循 `ADR-0001` 單向邊界）

| 互動對象 | 相依方向與介面／契約 | 用途與邊界說明 |
| :--- | :--- | :--- |
| **`catalog`** | `ordering → catalog.api`（同步唯讀批次查詢） | 結帳前即時驗證 SKU 上架可售狀態、比對 `expectedPriceMinor` 並擷取商品名稱、規格屬性與 `seller_id` 建立訂單明細快照 |
| **`inventory`** | `ordering → inventory.api`（同步 API＋實作回呼介面）<br/>`ordering → Outbox`（非同步指令 `mercato.inventory.commands.v1`） | 1. 無外層交易呼叫 `reserve(checkoutId, paymentDeadlineAt, lines)`、寬限期呼叫 `reacquire(checkoutId)`、建單失敗補償呼叫 `release`<br/>2. 同交易寫出三種標準指令：`commit_reservation`、`release_reservation`、`cancel_restock`<br/>3. 實作 `inventory.api.CheckoutOrderLookup` 供孤兒預留掃描反查（零循環依賴） |
| **`cart`** | 非同步事件 `mercato.order.events.v1`（`mercato.order.created`） | 建單成功後由 `cart` 消費並按購買數量精準扣減（搭配 Inbox 去重）；`ordering` 不直接依賴 `cart` 實作，扣減失敗不影響訂單與庫存 |
| **`payment`** | 非同步事件 `mercato.payment.events.v1`（接收）與指令 `mercato.payment.commands.v1`（發出）；`payment → ordering.api` 唯讀查詢，`ordering` 不依賴 `payment` 程式 | 接收付款確認／明確失敗／退款完成通知；於 `CANCELLING`、逾寬限期晚到付款、寬限期缺貨與雙重付款情境觸發全額自動退款 |
| **`iam`** | `ordering → iam.api`（權限點＋`AuditLogWriter`） | 買家 `ROLE_BUYER` 與 `ACTIVE` 狀態即時查核；後台 `order:read`、`order:ship`、`order:cancel` 權限點把關；後台接單、出貨、送達、取消寫入 IAM 審計（且嚴禁明文手機／地址）；P1 預留實作 `AccountDeactivationCheck` |
| **`outbox-core` / `event-envelope`** | `ordering → libs/outbox-core`、`libs/event-envelope` | 透過 `OutboxWriter` 同交易寫出訂單事件、庫存指令與退款指令，並以 `InboxGuard` 確保消費付款與退款事件之冪等性 |

### 6.3 給架構師 Henry（SA/SD）的關鍵收斂項目（已於 v1.1 收斂）

1. **結帳冪等鍵衝突錯誤碼**：統一為 **`409 IDEMPOTENCY_KEY_CONFLICT`**（Owner 2027-01-01 拍板），`mercato.md` 與 `p0a-test-plan.md` 已同步。
2. **後台權限點與 IAM 審計白名單**：沿用程式既有的 `order:read`、`order:ship`、`order:cancel`，新增買家的 `order:own:confirm_receipt`；審計白名單只含 `status`、`version`、`carrier`、`trackingNumber`，見設計第十節。
3. **取消原因與 `order_no`**：買家與後台取消一律必填 5 至 500 個 Unicode 字元；單號日期用台北時區，六碼用安全亂數並排除 `0 O 1 I L U`，撞號重產最多 5 次，見設計 8.5 節。
4. **分波與模組六切點**：見設計第十四節。重點是 `payment` 的退款指令消費者要先於第一筆付款成功事件上線。

---

## 七、驗收標準與錯開交棒順序

### 7.1 功能驗收標準（對應 `ORD-FR-001` ～ `ORD-FR-010`）

| 需求編號 | 驗收標準（Acceptance Criteria） |
| :--- | :--- |
| `ORD-FR-001` | 1. 缺 `Idempotency-Key`、超過 50 種 SKU、單品數量不在 `1`～`99`、重複 `skuId` 或缺收件資訊回 `400 INVALID_REQUEST`。<br/>2. 同 `(buyer_id, Idempotency-Key)` 同內容併發 20 次與重啟後重送只產生 1 筆訂單且回應一致；同鍵不同內容回 `409 IDEMPOTENCY_KEY_CONFLICT`。<br/>3. 商品下架／停售／不存在回 `409 ITEM_UNAVAILABLE`；任一 SKU 變價回 `409 PRICE_CHANGED` 並附全部變價品項最新價格，兩者皆**不建立訂單且不預留任何庫存**。 |
| `ORD-FR-002` | 1. 預留庫存於無外層訂單交易下呼叫；多品項任一缺貨回 `409 OUT_OF_STOCK` 並一次列出全部缺貨 SKU（不揭露可售量），零部分預留。<br/>2. 建單本地交易失敗時立即補償釋放庫存，同鍵重試換用新 `checkout_id` 可成功建單；預留後模擬當機遺漏補償，孤兒預留掃描反查確認 `NOT_FOUND` 後自動釋放。 |
| `ORD-FR-003` | 1. 訂單具 `ord_` 加 UUIDv7 主鍵與唯一對外單號（`ORD-YYYYMMDD-XXXXXX`），前後台清單皆可依單號查詢。<br/>2. 下單後賣家改價或下架商品，既有訂單明細之品名、規格、單價與總額完全不變；收件人姓名、手機、地址鎖定為不可變快照。<br/>3. P0 訂單 `currency = 'TWD'`、`shipping_fee = 0`、`discount_amount = 0`、`total_amount = subtotal`，且金額皆為 `100` 之倍數；資料表與 API 保留全部金額與 `checkout_id`／`seller_id` 欄位。 |
| `ORD-FR-004` | 1. 建單寫入 `payment_deadline_at = created_at + 15m` 且後續重試永不變更；刷卡被拒維持 `PENDING_PAYMENT` 與 `HELD`，期限內換卡可成功，超過期限之新付款請求直接拒絕不扣款。<br/>2. 以注入 `Clock` 推進超過 15 分鐘後觸發逾時掃描，訂單 CAS 轉 `EXPIRED`、寫入狀態歷程並同交易送出 `Release` 釋放庫存。 |
| `ORD-FR-005` | 1. 同結帳重複收到兩筆不同成功付款時，`settled_payment_id` 鎖定第一筆成立的付款，第二筆自動全額退款；同 `paymentId` 重送（含不同事件編號）冪等略過，且不因之後補貨而改變裁決。<br/>2. 以注入 `Clock` 驗證 `first_confirmed_at` 位於期限內、期限 + 30m、期限 + 30m + 1ms 三邊界：寬限期內 `PENDING_PAYMENT` 直接轉 `PAID` 送 `Commit`；寬限期內 `EXPIRED` 呼叫 `reacquire`，有貨轉 `PAID`、缺貨維持 `EXPIRED` 並自動退款；超過寬限期或已取消一律退款。<br/>3. 模擬 `reacquire` 成功後、更新 `PAID` 前當機並推過寬限期重啟，交易已回滾，仍依不可變 `first_confirmed_at` 冪等收斂為 `PAID`，不誤退款。 |
| `ORD-FR-006` | 1. `PENDING_PAYMENT` 買家自助取消（必填原因）立刻轉 `CANCELLED` 並送 `Release`。<br/>2. `PAID` 與 `PREPARING` 買家自助取消（必填原因）或後台取消（必填原因＋IAM 審計）轉不可逆 `CANCELLING`、同交易送 `CancelRestock` 並觸發全額退款，退款完成後轉 `CANCELLED`。<br/>3. Barrier 併發 100 輪測試 `PREPARING` 取消撞出貨：每輪恰好一方勝出、敗方回 `409 INVALID_STATUS_TRANSITION`，絕不出現出貨又退款。<br/>4. `SHIPPED`／`DELIVERED`／`COMPLETED` 嘗試取消一律回 `409 INVALID_STATUS_TRANSITION`。 |
| `ORD-FR-007` | 1. 後台營運依序執行接單（`PAID → PREPARING`）、出貨（必填物流商與追蹤單號，`PREPARING → SHIPPED`）、標記送達（`SHIPPED → DELIVERED`）皆成功並寫入不可變狀態歷程與 IAM 審計。<br/>2. 跳步或逆向等非法狀態轉換一律回 `409 INVALID_STATUS_TRANSITION` 並以獨立交易留存拒絕紀錄。 |
| `ORD-FR-008` | 1. 買家對本人 `DELIVERED` 訂單按確認收貨立刻轉 `COMPLETED`。<br/>2. 以注入 `Clock` 推進至 `delivered_at + 7 天`（或設定值）觸發排程，訂單自動 CAS 轉 `COMPLETED` 並寫入狀態歷程；兩路徑併發觸發僅生效一次。 |
| `ORD-FR-009` | 1. 買家僅能查詢本人訂單，查詢或操作他人訂單回 `404 NOT_FOUND`；後台員工 Token 呼叫買家端點回 `403 FORBIDDEN`。<br/>2. 後台列表回應一律遮罩收件人姓名與手機且不含地址；具 `order:read` 進入單筆詳情可見完整收件資訊。<br/>3. 後台寫入（接單、出貨、送達、取消）皆具完整 IAM 審計，且應用程式日誌與審計明細零明文手機與地址。 |
| `ORD-FR-010` | 1. `CheckoutOrderLookup` 正確映射所有訂單狀態，查無訂單明確回 `NOT_FOUND`，DB 異常時拋出例外觸發 `inventory` Fail-Safe 跳過；`arch-tests/` 確認零循環依賴。<br/>2. 下單成功後購物車僅精準扣減本次購買數量（保留未勾選與他裝置新加品項）；故意注入購物車消費失敗時，已成立之訂單與庫存預留完全不受影響。 |

> **補充 NFR 驗收點**：P0a 16 項失敗情境與 R1／R2 於 CI 連續 20 次全數通過且不變量 I1–I10 恆成立；1,000 併發搶購最後 1 件（關閉限流）恰好 1 成功、999 筆 `409 OUT_OF_STOCK`、零 `5xx`；業務 SQL 零 `NOW()`／`CURRENT_TIMESTAMP`；全部錯誤符合 RFC 9457 `application/problem+json`；日誌與審計零明文手機／地址；`arch-tests/`（ArchUnit＋Spring Modulith）全數通過。

### 7.2 跨團隊錯開交棒順序

為避免架構、契約與跨模組切點未收斂前並行造成重工，本模組採**四階段錯開交棒順序**：

| 執行順序 | 承接人／角色 | 交付目標 | 對應重點 |
| :---: | :--- | :--- | :--- |
| **Step 1（先行）** | **Henry**（SA / SD） | 模組五 SA／SD 細部設計（`docs/design/ordering.md`） | 1. 依據本 PRD 與 [`ADR-0005`](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md) 設計 `mercato_ordering` 完整 ERD（`checkout_sessions`、`orders`、`order_items`、`order_status_history` 等，物流資料放在 `orders`、Flyway `V2+`）、狀態機與 CAS SQL、分離交易與補償流程。<br/>2. 收斂第六節 6.3 之錯誤碼（`409 IDEMPOTENCY_KEY_CONFLICT`）、IAM 權限點與審計遮蔽白名單、`order_no` 產生策略、以及與 `payment`／`inventory`／`cart` 的事件與介面契約。 |
| **Step 2（待 SA／SD 定稿後）** | **後端團隊**（Backend） | OpenAPI Spec（`docs/api/ordering-openapi.yaml`）與資料庫 Migration | 產出買家端（`/api/v1/checkouts`、`/api/v1/orders/**`）與後台端（`/api/v1/admin/orders/**`）完整 OpenAPI 契約，明確定義遮罩與詳情 DTO、必填欄位、RFC 9457 錯誤碼與 `details` 結構。 |
| **Step 3（待 OpenAPI 定稿後）** | **Alex**（UI / UX）、**Mary**（QA）、**Dennis**（DevOps） | UI Spec、QA 測試計畫與 RTM、觀測告警規則 | - **Alex**：設計買家結帳確認（變價／缺貨提示、收件表單）、訂單列表／詳情／取消／確認收貨，以及後台訂單列表遮罩與詳情履約 UI Spec。<br/>- **Mary**：以 `ORD-FR-001` ～ `ORD-FR-010` 與 `ORD-NFR-001` ～ `ORD-NFR-005` 建立 RTM，覆蓋 16 項失敗情境、R1／R2、取消撞出貨 100 輪 Barrier、7 天可控時鐘自動完成與零明文 PII 檢查。<br/>- **Dennis**：建立逾時排程積壓、非法狀態轉換、寬限期缺貨退款與 Outbox 失敗 Grafana 告警規則。 |
| **Step 4（待契約與計畫就緒後）** | **後端團隊**（Backend） | 模組五分波實作與 CI 20 連過驗證 | 依 `mercato.md` 第十一節分波落地：<br/>- **Wave 1（第 7 項）**：冪等結帳、價格防呆、預留與建單分離、明細與收件快照、狀態機基礎、買家查詢與購物車扣減事件。<br/>- **Wave 2（第 9 項）**：15 分鐘逾時掃描、付款確認與 30 分鐘寬限期恢復（`reacquire`）、`CheckoutOrderLookup` 實作與孤兒掃描整合。<br/>- **Wave 3（第 10 項）**：買家與後台取消、`CANCELLING` 不可逆回補與退款連動、取消撞出貨 CAS 仲裁。<br/>- **Wave 4（第 11 項）**：後台接單／出貨／送達、7 天自動完成與確認收貨、列表遮罩、詳情權限與 IAM 審計。 |
