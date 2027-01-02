# 模組六：付款與金流（Payment）PRD & SRS

> **文件用途**：作為 `mercato` 模組六「付款與金流（`payment`）」的產品需求（PRD）與軟體需求規格（SRS）單一事實來源（SSOT），供架構設計（SA/SD）、OpenAPI 契約、介面規格（UI）、後端分波實作（API/DB）、測試追蹤矩陣（RTM）與維運監控基線直接參照。
> **依據文件**：[`mercato.md`](../mercato.md) v1.5.1、[`ADR-0001`](../adr/ADR-0001-naming-schema-per-module-and-boundary-enforcement.md)、[`ADR-0004`](../adr/ADR-0004-transactional-outbox-and-event-publisher-abstraction.md)、[`ADR-0005`](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md)、[`ADR-0012`](../adr/ADR-0012-jooq-data-access.md)、[`p0a-test-plan.md`](../p0a-test-plan.md)、[`docs/iam/prd-srs.md`](../iam/prd-srs.md)、[`docs/ordering/prd-srs.md`](../ordering/prd-srs.md)
> **所屬模組**：`payment`（PostgreSQL Schema：`mercato_payment`）
> **版本與狀態**：v1.0（2027-01-01）— 依據 Owner 2027-01-01 逐條拍板之模組六 4 項核心業務與安全決策與 `ADR-0005` 定稿，待架構師 Henry 於 SA/SD 階段完成細部設計與契約收斂；v1.1（2027-01-02）— 依 [`design/payment.md`](../design/payment.md) 更正契約、去重方式、退款重試步驟與權限點，業務決策與數值未變
> **關聯設計文件**：[`docs/design/payment.md`](../design/payment.md)、[`ADR-0017`](../adr/ADR-0017-payment-single-confirmation-and-mock-psp-isolation.md)
> **需求編號空間**：功能需求 `PAY-FR-001` ～ `PAY-FR-010`、非功能需求 `PAY-NFR-001` ～ `PAY-NFR-005`

---

## 一、文件資訊、產品背景、需求編號與階段範圍

### 1.1 產品背景與模組定位

付款與金流（`payment`）是 `mercato` 電商平台 P0a 交易核心（涵蓋第 8、9、10、12 項）的帳務與金流整合中樞，負責向外部金流商（PSP）發起線上刷卡扣款與全額退款、接收並驗簽非同步 Webhook 通知、針對結果不明交易執行主動查單、產出每日不可變金流對帳報告，並與模組五（`ordering`）協同守住「不雙扣、不漏退、帳實相符」的金融級不變量。

本模組的架構與業務邊界遵循以下核心原則：
- **綁定 `checkout_id` 而非單一訂單**：付款紀錄一律綁定 `checkout_id`（`partition_key` 統一使用 `checkoutId`），為 P2 多賣家拆單「一次付款、分店履約」預留結構；一次結帳僅允許一筆有效付款，配合 `ordering` 之 `settled_payment_id` 鎖定第一筆成功付款，同結帳多餘成功付款一律自動全額退款。
- **統一 `PaymentGateway` 抽象與安全測試邊界**：P0a 專注線上即時刷卡（`TWD` 整數 minor units），透過統一 `PaymentGateway` 介面串接可注入故障之 **Mock PSP**，以自動化覆蓋 [`mercato.md`](../mercato.md) 第十節 16 個失敗情境，並確保 P1 可無痛切換 Stripe 測試模式；Mock PSP 僅限本機與測試環境啟用，正式與展示環境強制關閉。
- **單一確認時間基準與獨立退款生命週期（對齊 [`ADR-0005`](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md)）**：我方首次確認扣款成功當下以注入 `Clock` 寫入不可變 `first_confirmed_at` 交由 `ordering` 執行 30 分鐘寬限期仲裁；退款擁有獨立狀態機，首次呼叫加最多 5 次自動重試仍失敗轉 `MANUAL_REVIEW` 告警，由後台提供「重新呼叫金流商退款（Retry）」與「限定 `SUPER_ADMIN` 之人工線下結案（Mark Manual Settled）」雙動作收尾。
- **每日不可變對帳與安全隱私底線**：每日排程（並支援手動指定日期重跑）產出不可變對帳報告與四類差異清單，發現差異即告警並由人工核對標記處置（**系統絕不自動改帳或自動補退**）；Webhook 強制 HMAC-SHA256 驗簽、±5 分鐘防重放與金流商事件編號去重；全系統嚴守 PCI-DSS 最低限度隱私原則，**嚴禁儲存或記錄完整卡號、CVV 與有效期限**。

### 1.2 專案階段範圍與明確不做（Non-Goals）

| 階段 | 定位 | 本模組（`payment`）涵蓋範圍 |
| :--- | :--- | :--- |
| **P0（本階段實作）** | 線上刷卡核心、故障驗證、退款閉環與每日對帳 | 綁定 `checkout_id` 之線上即時刷卡付款（幣別僅限 `TWD` 整數 minor units，為 `100` 之倍數）；統一 `PaymentGateway` 介面＋僅限本機／測試環境啟用之可注入故障 Mock PSP；逾 `payment_deadline_at` 直接拒絕新付款不扣款；明確失敗（刷卡被拒）維持待付款允許原期限內換卡重試不延時；逾時結果不明（`UNKNOWN`）主動查單排程（逾期仍持續查單）；Webhook 強制 HMAC-SHA256 驗簽＋±5 分鐘時間戳防重放＋金流商事件編號去重＋金額幣別一致核對；寫入不可變 `first_confirmed_at` 交由 `ordering` 執行 30 分鐘寬限期仲裁與 `settled_payment_id` 防重複付款；獨立全額退款生命週期（首次＋最多 5 次自動重試失敗轉 `MANUAL_REVIEW` 告警）；後台 `MANUAL_REVIEW` 雙動作收尾（Retry 與限 `SUPER_ADMIN` 之線下結案）；每日凌晨與後台手動指定日期之不可變金流對帳報告、四類差異分類、告警與人工處置標記；PCI-DSS 零敏感卡號／金鑰儲存與 IAM 審計 |
| **P1（前台與展示串接）** | 真實測試金流與前後台操作介面 | 透過既有 `PaymentGateway` 介面無痛切換 **Stripe 測試模式**（含真實 Stripe Webhook 簽章驗證適配器）；買家前台（Nuxt）刷卡結帳導引與付款結果頁；管理後台（React）退款 `MANUAL_REVIEW` 處理與每日對帳差異檢視介面 |
| **P2（多賣家平台化與售後）** | 拆單付款、部分退款與多幣別擴充 | 單一 `checkout_id` 對應多賣家子訂單一次付款與賣家撥款結算；退換貨與部分退款（多筆累計退款不超過實收金額）；多幣別與匯率處理；獨立拆分為 `payment-service` 並改走 Kafka 事件匯流排 |

#### P0 明確不做（Non-Goals）

以下項目明確排除於 P0 範圍之外，避免需求蔓延與過度設計：
1. **ATM 虛擬帳號、超商代碼繳費與貨到付款（COD）**：P0 專注線上即時刷卡單一金流形態，不納入非即時入帳或線下代收方式。
2. **部分退款與退換貨售後**：P0 僅支援整筆結帳之全額退款，不支援單一品項部分退款、退換貨單或多次累計退款（留待 P2）。
3. **分期付款與定期定額扣款**：不提供信用卡分期期數、利率試算或訂閱制自動續扣。
4. **多幣別付款與匯率結算**：P0 僅支援台幣（`TWD`），保留 `currency` 欄位供未來擴充，不建置外幣收單或即時匯率換算。
5. **電子錢包餘額、儲值金與點數折抵**：不建置站內錢包帳戶、儲值餘額、購物金或混合支付拆分。
6. **真實 Stripe 正式金流串接與多金流路由**：P0a 以 Mock PSP 完成交易正確性與 16 項失敗情境驗證，P1 切換 Stripe 測試模式，不於 P0 串接正式收單商戶帳號或多金流切換路由。

### 1.3 需求編號索引（供 QA RTM 與 SA/SD 參照）

#### 功能需求（Functional Requirements）

| 需求編號 | 名稱 | P0 範圍 | P1 / P2 預留 |
| :--- | :--- | :--- | :--- |
| `PAY-FR-001` | 發起線上即時刷卡付款與逾期拒收 | 綁定 `checkout_id`、幣別限 `TWD` 整數 minor units、帶 `Idempotency-Key` 透過 `PaymentGateway` 發起刷卡；超過 `payment_deadline_at` 或結帳已取消／已結清直接拒絕不向金流商扣款 | P1：切換 Stripe 測試模式；P2：多賣家拆單一次付款、多幣別 |
| `PAY-FR-002` | 明確失敗換卡重試與防重複扣款（`settled_payment_id`） | 刷卡被拒等明確失敗標記該筆付款 `FAILED`，維持訂單 `PENDING_PAYMENT` 與庫存預留供原期限內換卡重試（不延時）；遲到舊卡失敗不倒退狀態；配合 `ordering` 之 `settled_payment_id` 鎖定第一筆成功付款，多餘成功付款一律自動全額退款 | P2：支援失敗原因細化導引 |
| `PAY-FR-003` | 金流結果不明（逾時）主動查詢排程 | 金流呼叫逾時標記 `UNKNOWN`，絕不單憑逾時判失敗或釋放庫存；排程定期主動查單，逾 `payment_deadline_at` 仍不明時訂單照常轉 `EXPIRED` 但持續查單直至確認結果 | P1：對接 Stripe PaymentIntent 狀態查詢 |
| `PAY-FR-004` | Webhook 驗簽、防重放、金額核對與冪等入帳 | 強制 HMAC-SHA256 恆定時間驗簽＋±5 分鐘時間戳視窗防重放（失敗回 `401` 並計入安全告警）＋`(provider, provider_event_id)` 冪等去重＋金額／幣別一致核對；亂序或重複通知不重複生效且不倒退狀態 | P1：Stripe Webhook 簽章 Header 適配器 |
| `PAY-FR-005` | `first_confirmed_at` 寫入與 `ordering` 寬限期仲裁協作 | 首次確認成功當下以注入 `Clock` 寫入不可變 `first_confirmed_at`，同交易寫出 `mercato.payment.events.v1`（`partition_key = checkoutId`）交由 `ordering` 走 30 分鐘寬限期仲裁；恢復失敗、逾寬限期或已取消一律觸發全額自動退款 | P2：拆單結帳多訂單通知推進 |
| `PAY-FR-006` | 獨立全額退款生命週期與最多 5 次自動重試 | 獨立狀態機 `PENDING → PROCESSING → SUCCEEDED / MANUAL_REVIEW`；帶退款冪等鍵呼叫金流商；首次加最多 5 次自動重試（可設定）仍失敗轉 `MANUAL_REVIEW` 並告警，訂單維持 `CANCELLING`；成功則發事件推進 `CANCELLING → CANCELLED` | P2：支援部分退款與累計金額上限檢核 |
| `PAY-FR-007` | `MANUAL_REVIEW` 退款後台雙動作收尾 | 雙動作收尾：（1）`OPS_ADMIN`／`SUPER_ADMIN` 執行「重新呼叫金流商退款（Retry）」；（2）**限定 `SUPER_ADMIN`** 執行「人工線下已退款結案（Mark Manual Settled）」，必填憑證單號與原因並寫入 IAM 審計，轉 `SUCCEEDED` 推動 `CANCELLING → CANCELLED` | P1：後台退款人工處理 SPA 畫面 |
| `PAY-FR-008` | 每日與手動金流對帳及差異人工處置 | 每日凌晨排程＋後台指定日期手動重跑，產出不可變對帳報告；四類差異（`MISSING_LOCAL`、`MISSING_PSP`、`AMOUNT_MISMATCH`、`STATUS_MISMATCH`）觸發告警並由人工核對標記處置備註（寫入 IAM 審計），**絕不自動改帳或自動補退** | P1：後台對帳差異管理畫面與匯出；P2：多賣家分帳對帳 |
| `PAY-FR-009` | 可注入故障之 Mock PSP 與環境安全邊界 | 實作 `PaymentGateway` 供自動化覆蓋 16 個失敗情境（成功、被拒、逾時不明、Webhook 延遲／重複／亂序、退款失敗、對帳差異）；**僅限本機／測試環境**開關啟用，正式與展示環境強制關閉並 Fail-Fast 防呆 | P1：於展示與測試環境切換 Stripe 測試模式 |
| `PAY-FR-010` | 前後台查詢、PCI-DSS 最低限度隱私與 IAM 審計 | 買家僅查本人結帳付款（越權回 `404`）；後台依權限點查詢付款／退款／對帳；全系統嚴禁儲存或記錄完整卡號、CVV、有效期限與金流密鑰，僅存交易編號、卡別與末四碼（可選）；所有後台寫入寫入 IAM 審計 | P1：前後台查詢介面整合 |

#### 非功能需求（Non-Functional Requirements）

| 需求編號 | 類別 | 核心目標 |
| :--- | :--- | :--- |
| `PAY-NFR-001` | 金融級冪等與防雙扣雙退 | 付款發起、金流商扣款／退款呼叫、`settled_payment_id`、Webhook 事件編號與退款建立全鏈路冪等；守住不變量 I4、I5、I7，P0a 16 項失敗情境與 R1／R2 於 CI 連續 20 次通過 |
| `PAY-NFR-002` | 安全驗簽與零敏感資料儲存 | HMAC-SHA256 恆定時間驗簽＋±5 分鐘防重放；嚴禁資料庫、日誌、審計與事件出現 PAN／CVV／有效期限／API Key／Webhook Secret；Mock PSP 非許可環境啟動 Fail-Fast；錯誤遵循 RFC 9457 |
| `PAY-NFR-003` | 可控時間與零 SQL `NOW()` | 所有時間判斷（`first_confirmed_at`、Webhook ±5 分鐘視窗、主動查單、退款退避重試、對帳日期）一律使用應用層注入之 `java.time.Clock`（UTC `TIMESTAMPTZ`），業務 SQL 嚴禁 `NOW()` 或 `CURRENT_TIMESTAMP` |
| `PAY-NFR-004` | 可觀測性與金融告警基線 | 對接 OpenTelemetry 與 Grafana LGTM，以 `checkout_id`、`payment_id`、`refund_id`、`correlationId`、`traceparent` 串聯追蹤；低基數指標規範；涵蓋 Webhook `401`、`MANUAL_REVIEW`、對帳差異與 Outbox `FAILED` 告警 |
| `PAY-NFR-005` | 模組隔離與 P1／P2 擴充性 | 獨佔 `mercato_payment` Schema，禁跨 Schema FK／`JOIN`，`arch-tests/` 把關；透過統一 `PaymentGateway` 介面支援 P1 無痛切換 Stripe，綁定 `checkout_id` 與保留 `currency` 支援 P2 多賣家拆單 |

---

## 二、角色與權限矩陣（接軌模組一 IAM）

本模組完全對接 [`docs/iam/prd-srs.md`](../iam/prd-srs.md) 的雙 Realm 隔離（`mercato-buyer` 與 `mercato-staff` 嚴格分離）、帳號狀態即時查核與資料驅動 RBAC（後端一律以權限點把關，不在業務邏輯寫死角色名稱）：

| 角色 | 所屬 Realm / 授權範圍 | 階段狀態 | 本模組操作權限與邊界 |
| :--- | :--- | :--- | :--- |
| **已登入買家（`ROLE_BUYER`）** | `mercato-buyer`（`ACTIVE` 狀態） | **P0 啟用** | 可呼叫買家端付款端點（`/api/v1/checkouts/{checkoutId}/payments`、`/api/v1/payments/{paymentId}` 等）：對本人 `checkout_id` 發起刷卡付款、期限內換卡重試、查詢本人付款與退款進度（權限點 `payment:own:create`、`payment:own:read`）；**嚴格限存取本人結帳與付款**，存取他人資源一律回 `404 NOT_FOUND`；帳號非 `ACTIVE`（停權／停用／註銷）一律回 `403 ACCOUNT_NOT_ACTIVE` |
| **未登入訪客（`GUEST`）** | 無 Token／匿名 | **P0 拒絕** | 存取任何買家或後台付款端點一律回傳 `401 UNAUTHENTICATED`（外部金流商 Webhook 端點另走專屬 HMAC-SHA256 驗簽機制，不採 Keycloak JWT） |
| **平台營運（`OPS_ADMIN`）** | `mercato-staff`（強制 MFA）<br/>`scope_type = PLATFORM` | **P0 啟用** | 透過後台端點（`/api/v1/admin/payments/**`、`/api/v1/admin/refunds/**`、`/api/v1/admin/reconciliations/**`）與資料驅動權限點操作：<br/>- `payment:refund:read`：查詢付款與退款清單／詳情（含 `MANUAL_REVIEW` 待辦）<br/>- `payment:refund:retry`：對 `MANUAL_REVIEW` 退款執行「重新呼叫金流商退款（Retry）」<br/>- `payment:reconciliation:read`：檢視每日不可變對帳報告與差異明細<br/>- `payment:reconciliation:run`：手動指定日期重跑對帳<br/>- `payment:reconciliation:resolve`：對對帳差異標記人工處置狀態與備註<br/>- **不可執行 `payment:refund:manual_settle`**（線下結案限定 `SUPER_ADMIN`）；**禁止持 `mercato-staff` Token 呼叫前台買家端點**（回 `403 FORBIDDEN`） |
| **超級管理員（`SUPER_ADMIN`）** | `mercato-staff`（強制 MFA）<br/>`scope_type = PLATFORM` | **P0 啟用** | 擁有 `OPS_ADMIN` 上述全部權限點，並獨享高風險保留權限點：<br/>- **`payment:refund:manual_settle`（限定 `SUPER_ADMIN`）**：對 `MANUAL_REVIEW` 退款執行「人工線下已退款結案（Mark Manual Settled）」，必填線下退款憑證單號與原因並強制寫入 IAM 審計；該權限點列為 `SUPER_ADMIN` 保留權限，禁止授權予其他自訂角色（違反回 `409 RESERVED_PERMISSION`） |
| **外部金流商（PSP Webhook / Mock PSP）** | 無 Keycloak JWT；採專屬 HMAC-SHA256 簽章＋±5 分鐘視窗 | **P0 啟用** | 僅可呼叫 Webhook 接收端點（如 `POST /api/v1/webhooks/payments/{provider}`）；簽章不符或時間戳超出 ±5 分鐘視窗一律回 `401 UNAUTHENTICATED` 並觸發安全告警指標 |
| **系統排程與內部模組（`ordering`、`iam`）** | 內部介面／Outbox & Inbox 事件／背景排程 | **P0 啟用** | - `payment` 背景排程：執行 `UNKNOWN` 付款主動查單、退款自動退避重試（最多 5 次）與每日凌晨對帳<br/>- `ordering`：透過指令 topic `mercato.payment.commands.v1`（`mercato.payment.request_refund`）觸發全額退款，並消費 `mercato.payment.events.v1` 執行寬限期仲裁與推動 `CANCELLING → CANCELLED`<br/>- `iam`：提供 RBAC 權限點查核與不可竄改審計寫入（`AuditLogWriter`） |
| **賣家角色（`SELLER_OWNER`／`SELLER_STAFF`）** | `mercato-buyer`<br/>`scope_type = SELLER`（`scope_id = seller_id`） | **P2 預留** | 僅可查詢歸屬自身 `seller_id` 之撥款結算與收款摘要，嚴禁存取他店帳務或平台金流設定 |

> **跨帳號隔離與防 IDOR 原則**：前台買家發起或查詢付款不接受外部傳入 `buyerId`，一律由已驗證 JWT 之 `subject` 解析 `buyer_id` 並核對 `checkout_id` 歸屬；存取非本人之 `checkout_id` 或 `payment_id` 一律回傳 `404 NOT_FOUND`，不透露該筆資源是否存在。

---

## 三、功能需求（FR）與業務規則（Owner 2027-01-01 拍板定案）

### `PAY-FR-001`：發起線上即時刷卡付款與逾期拒收（P0 實作）

- **需求描述**：買家於結帳建單成功取得 `checkout_id` 後，於 15 分鐘付款期限內發起線上即時刷卡扣款；系統須強制冪等防護、驗證結帳歸屬與期限，並透過統一 `PaymentGateway` 介面執行收單。
- **業務規則**：
  1. **付款綁定 `checkout_id` 與 P0 幣別／金額規則**：
     - 每筆付款嘗試皆綁定 **`checkout_id`**（不綁定單一 `order_id`），金額與幣別一律由 `ordering` 結帳單真相取得，**絕不信任前端傳入的應付金額**。
     - P0 僅支援**線上即時刷卡**，幣別限定 **`TWD`**，金額以整數最小貨幣單位（`*Minor`，依 ISO 4217 1 元 = `100`，須為 `100` 之倍數且大於 `0`）處理。
  2. **買家發起付款冪等性**：
     - 發起付款端點（如 `POST /api/v1/checkouts/{checkoutId}/payments`）**必須**攜帶 `Idempotency-Key` 標頭（缺漏或格式不合法回 `400 INVALID_REQUEST`）。
     - 以 `(buyer_id, checkout_id, Idempotency-Key)` 唯一綁定一筆付款嘗試（`payment_id`）：同鍵同內容重送回傳既有付款嘗試結果，絕不重複向金流商發起扣款；同鍵不同內容重送回傳 `409 IDEMPOTENCY_KEY_CONFLICT`。
  3. **嚴格前置檢查與逾期拒收（對齊 `ADR-0005` 案例 R2）**：
     - 發起付款前須確認該 `checkout_id` 歸屬當前買家（非本人或不存在回 `404 NOT_FOUND`）。
     - 若目前時間（由注入 `Clock` 取得）已**超過 `payment_deadline_at`**，或該結帳對應訂單已非待付款（如已 `PAID`、`EXPIRED`、`CANCELLING`、`CANCELLED`），或 `settled_payment_id` 已鎖定有效付款，一律直接拒絕並回傳 **`409`**（`PAYMENT_DEADLINE_PASSED`、`CHECKOUT_ALREADY_PAID` 或 `CHECKOUT_CANCELLED`），**絕不向金流商發起扣款**。
  4. **金流呼叫與短交易隔離**：
     - 須先於 `mercato_payment` 本地交易建立付款嘗試紀錄（初始狀態 `PENDING`）後，於**無外層資料庫交易**下呼叫 `PaymentGateway.charge(...)`（並傳遞我方冪等鍵防金流端重複扣款），避免外部網路延遲鎖住資料庫連線池。
     - 依金流商同步回應更新狀態：明確成功轉 `SUCCEEDED`（走 `PAY-FR-005`）、明確失敗轉 `FAILED`（走 `PAY-FR-002`）、處理中或逾時無明確回應轉 `UNKNOWN`（走 `PAY-FR-003`）。

### `PAY-FR-002`：明確失敗換卡重試與防重複扣款（`settled_payment_id`）（P0 實作）

- **需求描述**：明確區分「刷卡被拒」與「多頁重複扣款」兩種情境，既允許買家在原期限內換卡重試以兼顧體驗，亦徹底防範同一筆結帳被重複收款。
- **業務規則**：
  1. **明確失敗允許原期限內換卡重試（對齊 `ADR-0005` 案例 R1、R2）**：
     - 當金流商回報明確失敗（例如餘額不足、發卡行拒付、卡片驗證失敗）時，該筆付款嘗試轉為 **`FAILED`**（保存我方定義之非敏感失敗代碼）。P0 只留存本地失敗紀錄，不發布付款失敗事件。
     - 訂單維持 `PENDING_PAYMENT` 且保留庫存預留（`HELD`），買家可攜帶**新的 `Idempotency-Key`** 於**原 `payment_deadline_at` 內**換卡重新發起付款嘗試。
     - **重試絕不延長 `payment_deadline_at`**；超過原期限才送出之換卡重試直接依 `PAY-FR-001` 拒絕且不扣款。
  2. **遲到失敗通知防倒退**：
     - 若買家首次付款失敗後迅速換卡成功（訂單已轉 `PAID`），隨後遲到的舊卡失敗 Webhook 或查單回應僅可更新對應舊 `payment_id`（且若該 `payment_id` 已達終態則忽略），**絕不可倒退訂單狀態或影響有效付款**。
  3. **一次結帳僅一筆有效付款（`settled_payment_id`，覆蓋情境 13）**：
     - 當買家開啟多分頁同時送出兩筆（或以上）不同 `Idempotency-Key` 的刷卡請求，且金流商皆扣款成功時，兩筆付款皆會發送付款成功事件至 `ordering`。
     - `ordering` 以條件式原子更新鎖定 `checkout_sessions.settled_payment_id` 為第一筆抵達的 `payment_id`；其餘不同的成功 `payment_id` 皆判定為「同結帳多餘付款」，立即觸發 `payment` 建立全額自動退款（走 `PAY-FR-006`），原有效付款與訂單完全不受影響。

### `PAY-FR-003`：金流結果不明（逾時）主動查詢排程（P0 實作）

- **需求描述**：處理呼叫金流商時因網路抖動或金流商回應逾時導致結果不明（情境 5）的異常，避免誤判失敗而錯失已扣款交易或無止境卡死。
- **業務規則**：
  1. **結果不明（`UNKNOWN`）絕不輕易判失敗**：
     - 呼叫 `PaymentGateway.charge` 發生連線逾時、讀取逾時、5xx 或非明確終態回應時，該筆付款嘗試轉為 **`UNKNOWN`**（禁止單憑一次逾時直接標記 `FAILED`，亦不可觸發釋放庫存）。
  2. **主動查單背景排程**：
     - 背景排程定期掃描處於 `UNKNOWN`（或已送出但尚未取得終態）之付款紀錄，透過 `PaymentGateway.queryPayment`（以 `paymentId` 與已知的金流商交易編號查詢） 向金流商主動查詢交易真實結果，並依可控退避間隔重試（排程查詢時間一律由注入 `Clock` 傳入）。
  3. **逾 `payment_deadline_at` 仍持續查單**：
     - 在 `payment_deadline_at` 內結果仍不明時，訂單維持 `PENDING_PAYMENT` 且保留庫存。
     - 若超過 `payment_deadline_at` 仍未取得結果，`ordering` 逾時排程會照常將訂單轉為 `EXPIRED` 並釋放庫存；但 `payment` **不可放棄查詢**，須持續主動查單直至取得明確結果（成功或失敗）或超過最大查單窗口（可設定，逾時觸發人工核查告警）。
     - 若後續查出該筆交易其實已於金流商端扣款成功，立即寫入我方首次確認時間 `first_confirmed_at` 並送交 `ordering` 依 `PAY-FR-005` 走 30 分鐘寬限期仲裁（可恢復則轉 `PAID`，不可恢復則自動全額退款）。

### `PAY-FR-004`：Webhook 驗簽、防重放、金額核對與冪等入帳（P0 實作）

- **需求描述**：建立金融級外部 Webhook 接收防護閘道，防止偽造回呼、重放攻擊、篡改金額，以及因金流商重複或亂序投遞造成狀態倒退或重複入帳。
- **業務規則**：
  1. **強制三道安全驗證（Owner 2027-01-01 拍板）**：
     - **HMAC-SHA256 簽章驗證**：對原始請求主體（Raw Body）與時間戳組合計算 HMAC-SHA256，使用**恆定時間比對（Constant-Time Comparison）**核對請求標頭簽章，防範計時攻擊。
     - **時間戳視窗防重放（±5 分鐘）**：解析 Webhook 簽章時間戳，必須落於應用層注入 `Clock` 當前時間之 **±5 分鐘（300 秒）**以內；缺少時間戳、格式錯誤或超出視窗一律拒絕。
     - **驗簽／視窗失敗處理**：上述任一驗證失敗一律回傳 **`401 UNAUTHENTICATED`**（不洩漏預期簽章或內部細節），遞增安全告警指標並寫入結構化安全警告日誌（嚴禁記錄 Webhook Secret）。
  2. **事件 ID 冪等去重（覆蓋情境 6）**：
     - 通過驗簽後，以金流商事件唯一編號（`provider + provider_event_id`）在 `mercato_payment` 通知紀錄的唯一鍵執行去重（金流商編號是字串，`InboxGuard` 只收 UUID，因此不用於 Webhook）；重複抵達之相同事件直接回 `200 OK` 冪等略過，絕不重複入帳或重複發布事件。
  3. **金額與幣別一致核對**：
     - 根據通知內之 `payment_id`／`provider_transaction_id` 讀取本地付款紀錄，**強制核對 Webhook 回報之 `amount_minor` 與 `currency`（`TWD`）與本地紀錄完全一致**。
     - 若金額或幣別不一致，**拒絕入帳**，標記安全異常並觸發高優先級告警（不更新付款為 `SUCCEEDED`）。
  4. **亂序投遞不倒退（覆蓋情境 6）**：
     - 付款紀錄狀態更新一律採條件式更新（CAS），僅允許由非終態（`PENDING`、`UNKNOWN`）轉入終態（`SUCCEEDED`、`FAILED`）。
     - 已為 `SUCCEEDED` 之付款收到遲到 `FAILED` 或舊狀態通知直接忽略；已為 `FAILED` 之付款若意外收到成功通知（代表本地與金流狀態嚴重衝突）須觸發安全／帳務異常告警並交由對帳與人工核查。

### `PAY-FR-005`：`first_confirmed_at` 寫入與 `ordering` 寬限期仲裁協作（P0 實作）

- **需求描述**：完整落實 [`ADR-0005`](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md) 之單一確認時間基準與可靠事件交接，確保付款記錄後即使發生當機亦不掉單（情境 9），並讓 `ordering` 能確定性完成寬限期仲裁（情境 7、8、C）。
- **業務規則**：
  1. **不可變首次確認時間（`first_confirmed_at`）**：
     - 無論付款成功係由同步回應、Webhook 通知或主動查單首次確認，皆須在該次本地交易中以**應用層注入之 `Clock`** 寫入 **`first_confirmed_at`** 並永久鎖定（`COALESCE(first_confirmed_at, :now)` 或僅首次寫入）。
     - **嚴禁使用金流商回傳時間**（防外部時鐘偏移），亦**嚴禁於後續重試時覆寫為重試當下時間**。
  2. **同交易 Outbox 發布防掉單（情境 9）**：
     - 付款轉為 `SUCCEEDED` 時，於**同一個本地 ACID 交易內**透過 `OutboxWriter` 寫出 `mercato.payment.events.v1` 付款成功事件，**`partition_key` 統一使用 `checkoutId`**，Payload 攜帶 `checkoutId`、`paymentId`、`amountMinor`、`currency`、`firstConfirmedAt`（不含 `providerTransactionId`，`ordering` 用不到）。
     - 即使寫入成功後應用程式立刻當機，重啟後 Outbox Relay 會自動接續投遞至 `ordering`，確保零掉單。
  3. **與 `ordering` 仲裁邊界分工**：
     - `payment` **不自行判斷訂單是否過期或是否恢復庫存**，一律交由 `ordering` 依據 `first_confirmed_at` 對照 `payment_deadline_at + 30m` 仲裁。
     - 當 `ordering` 判定以下任一情境並發出退款指令（`mercato.payment.commands.v1` 的 `mercato.payment.request_refund`）時，`payment` 立即建立全額自動退款任務：
       1. 超過 30 分鐘寬限期之晚到付款（`first_confirmed_at > payment_deadline_at + 30m`）；
       2. 寬限期內 `EXPIRED` 訂單呼叫 `reacquire` 缺貨失敗；
       3. 訂單已由買家或後台取消（`CANCELLING`／`CANCELLED`）；
       4. `settled_payment_id` 已被另一筆付款鎖定（重複付款）。

### `PAY-FR-006`：獨立全額退款生命週期與最多 5 次自動重試（P0 實作）

- **需求描述**：建立與訂單取消解耦之獨立退款狀態機，透過冪等退款呼叫與自動重試吸收金流商短暫故障，並在重試耗盡時安全降級至人工介入（情境 11）。
- **業務規則**：
  1. **獨立退款狀態機與防重複建單**：
     - P0 僅支援全額退款（`refund_amount_minor == payment.amount_minor`、`currency = 'TWD'`）。
     - 每筆成功付款（`payment_id`）最多僅允許存在**一筆有效退款紀錄**（以 `payment_id` 唯一約束防重複退款，對齊不變量 I4、I5）。
     - 退款狀態機包含四個標準狀態：**`PENDING`**（已建立待執行）→ **`PROCESSING`**（已送出或重試呼叫金流商中）→ **`SUCCEEDED`**（退款完成，終態）或 **`MANUAL_REVIEW`**（自動重試耗盡待人工處理）。
  2. **冪等向金流商發起退款**：
     - 呼叫 `PaymentGateway.refund` 時，**固定使用該筆 `refund_id` 作為金流商退款冪等鍵**。
     - 金流商通常只在一段時間內保留冪等鍵，因此**每次重試前先以 `queryRefund` 查詢**：已成功就直接完成，查無或已失敗才再次送出。即使前次呼叫逾時但金流商已實際退款，後續重試亦不造成重複退款。
  3. **首次呼叫加最多 5 次自動重試（Owner 2027-01-01 拍板）**：
     - 退款建立後執行首次呼叫；若失敗（含網路逾時或金流商暫時性錯誤），保留於重試佇列由排程依退避策略執行**最多 5 次自動重試（次數與退避間隔皆可設定，時間由注入 `Clock` 計算）**。
     - 若首次加 5 次自動重試（合計 6 次呼叫）仍全部失敗，退款狀態原子轉為 **`MANUAL_REVIEW`**，記錄完整失敗次數與最後非敏感錯誤摘要，並**立即觸發高優先級告警**；對應訂單維持 **`CANCELLING`**。
  4. **退款成功聯動訂單結案**：
     - 退款轉為 **`SUCCEEDED`** 時，於**同一個本地 ACID 交易內**寫出 `mercato.payment.events.v1` 退款完成事件（`partition_key = checkoutId`），由 `ordering` 消費後以 CAS 將訂單由 `CANCELLING` 推進至 **`CANCELLED`**（若屬多餘付款或逾時晚到退款，訂單維持其原狀態不受影響）。

### `PAY-FR-007`：`MANUAL_REVIEW` 退款後台雙動作收尾（P0 實作）

- **需求描述**：針對自動重試耗盡進入 `MANUAL_REVIEW` 之退款，於後台提供完整檢視與明確權限分層之雙動作收尾能力，使異常訂單最終得以安全閉環。
- **業務規則**：
  1. **待處理清單查詢（`payment:refund:read`）**：
     - 具 `payment:refund:read` 權限之員工（`OPS_ADMIN`／`SUPER_ADMIN`）可查詢退款列表並篩選 `status = MANUAL_REVIEW`，檢視關聯之 `checkout_id`、`payment_id`、退款金額、觸發原因、已重試次數、最後失敗代碼與時間軸。
  2. **動作一：重新呼叫金流商退款（Retry）**：
     - **權限**：限具 **`payment:refund:retry`** 權限之 **`OPS_ADMIN` 與 `SUPER_ADMIN`** 執行。
     - **前置條件**：目標退款目前狀態必須為 **`MANUAL_REVIEW`**；其他狀態（如 `PENDING`、`PROCESSING`、`SUCCEEDED`）一律回傳 **`409 INVALID_STATUS_TRANSITION`**。
     - **執行流程**：以狀態 CAS 將退款由 `MANUAL_REVIEW` 轉回 `PROCESSING`（同交易寫入 IAM 審計），回 `202`，由背景退款執行緒以原退款冪等鍵先查再送，執行一次：
       - 若成功：轉 `SUCCEEDED` 並同交易寫出退款完成事件，推動訂單由 `CANCELLING → CANCELLED`。
       - 若仍失敗：更新錯誤紀錄並退回 `MANUAL_REVIEW`，維持告警狀態供後續再試或改採線下結案。
  3. **動作二：人工線下已退款結案（Mark Manual Settled）**：
     - **權限**：**嚴格限定 `SUPER_ADMIN`**（保留權限點 **`payment:refund:manual_settle`**）；`OPS_ADMIN` 或其他角色呼叫一律回傳 `403 FORBIDDEN`。
     - **前置條件**：目標退款目前狀態必須為 **`MANUAL_REVIEW`**；其他狀態回傳 **`409 INVALID_STATUS_TRANSITION`**。
     - **必填欄位與驗證**：
       - **線下退款憑證單號（`externalReferenceNo`）**：必填，去除前後空白（trim）後須為 3–128 Unicode 字元，不含控制字元，供財務對帳稽核。
       - **操作原因（`reason`）**：必填，驗證規則對齊全站規範——trim 後須介於 **5 至 500 Unicode 字元（含）**，不含控制字元；不符一律回傳 `400 INVALID_REQUEST`，嚴禁靜默截斷。
     - **結案前先查詢金流商**：已退款、處理中或剛送出不到 10 分鐘時拒絕並回 `409 REFUND_HANDLED_BY_PROVIDER`，避免線上線下各退一次；查詢失敗仍可結案，並於審計註明沒有查到結果。
     - **執行流程**：單一本地交易執行 CAS 將退款由 `MANUAL_REVIEW` 轉為 **`SUCCEEDED`**（記錄結案方式為人工線下結案、憑證單號、原因、操作者與 UTC 時間戳），於**同一交易內**寫入不可竄改之 IAM 審計紀錄與 `mercato.payment.events.v1` 退款完成事件，推動對應訂單由 `CANCELLING → CANCELLED`。

### `PAY-FR-008`：每日與手動金流對帳及差異人工處置（P0 實作）

- **需求描述**：建立自動化每日金流對帳機制以偵測我方帳目與金流商結算清單間的落差（情境 12），產出不可竄改之對帳報告，並以嚴格的人工處置原則避免自動化誤改帳。
- **業務規則**：
  1. **每日凌晨排程與手動指定日期重跑**：
     - 系統每日凌晨（排程時間可設定，以注入 `Clock` 決定對帳目標日期，預設為台北時間前一日，以金流商回報的處理時間決定歸屬日）自動執行對帳作業，透過 `PaymentGateway.fetchSettlementRecords` 分頁拉取金流商當日結算清單（含付款與退款明細），與 `mercato_payment` 本地紀錄逐筆核對。
     - 具 **`payment:reconciliation:run`** 權限之員工（`OPS_ADMIN`／`SUPER_ADMIN`）可於後台指定歷史日期手動觸發重跑對帳（同一天已在執行時回 `409 RECONCILIATION_IN_PROGRESS`，不需 `Idempotency-Key`），並寫入 IAM 審計。
  2. **不可變對帳報告（Immutable Reconciliation Report）**：
     - 每次對帳執行皆產出一份**不可變**之對帳報告主檔與差異明細（至少包含 `report_id`、`target_date`、`run_type`（排程／手動）、`executed_at`、我方筆數與總額、金流商筆數與總額、一致筆數、差異筆數與報告狀態）。
     - 同一日期手動重跑時，**必須新增一份新版本報告**，嚴禁覆寫或刪除既有對帳報告，確保完整財務稽核軌跡。
  3. **四類標準差異分類（Owner 2027-01-01 拍板）**：
     - 逐筆比對後，所有不一致項目必須明確分類為以下四類之一：
       1. **`MISSING_LOCAL`**：金流商結算清單存在該筆交易，但我方 `mercato_payment` 查無對應紀錄；
       2. **`MISSING_PSP`**：我方 `mercato_payment` 存在已成功之付款或退款紀錄，但金流商結算清單查無對應紀錄；
       3. **`AMOUNT_MISMATCH`**：雙方皆存在該筆交易紀錄，但金額或幣別不一致；
       4. **`STATUS_MISMATCH`**：雙方皆存在該筆交易紀錄，但最終狀態不一致（例如金流商顯示已扣款／已退款，我方仍為失敗／不明／待處理，或反之）。
  4. **差異告警與嚴格人工處置原則**：
     - 只要單次對帳報告發現**任一筆差異（`discrepancy_count > 0`）**，立即觸發對帳異常告警（寫入 `ERROR` 日誌並遞增對帳差異指標），並呈現於後台差異待辦清單（`payment:reconciliation:read`）。
     - 營運／財務人員（具 **`payment:reconciliation:resolve`** 權限）完成人工核對後，可針對單筆差異標記處置狀態（如 `OPEN → RESOLVED`）並填寫**必填處置備註（`resolutionNote`，trim 後 5–500 Unicode 字元）**，該處置操作強制寫入 IAM 審計（處置另存一筆不可修改的紀錄，不更新差異列，絕不竄改原始比對快照數據）。
     - **零自動改帳原則**：對帳作業**嚴禁自動修改我方付款／退款／訂單狀態，亦嚴禁自動發起補扣款或自動補退款**；一切帳務修正必須由人工核對後透過正式授權流程（如 `MANUAL_REVIEW` 雙動作或線下財務調整）處理。

### `PAY-FR-009`：可注入故障之 Mock PSP 與環境安全邊界（P0 實作）

- **需求描述**：提供高擬真且可程式化注入故障的 Mock PSP 實作，讓 P0a 能在無外部金流商依賴下於 CI 確定性驗證全部 16 項失敗情境，同時從啟動期杜絕 Mock PSP 流入展示或正式環境。
- **業務規則**：
  1. **統一 `PaymentGateway` 介面隔離**：
     - 所有對外金流操作（發起扣款、主動查詢交易、發起全額退款、拉取每日結算清單、驗證 Webhook 簽章）一律抽象為 `PaymentGateway` 介面（Webhook 驗簽另設獨立介面）。
     - P0a 實作 `MockPaymentGateway`（Mock PSP）；P1 新增 `StripePaymentGateway`（Stripe 測試模式）即可無痛切換，核心領域邏輯無須改寫。
  2. **嚴格環境安全邊界（Owner 2027-01-01 拍板）**：
     - Mock PSP 與其故障注入**僅限本機（`local`）與自動化測試（`test`）環境**透過明確設定開關啟用。
     - 於正式環境（`prod`）與展示環境（`staging`／`demo`）**強制關閉**：若組態偵測到非許可環境（啟用中的 Profile 不全是 `local`／`test`，包含完全沒有指定 Profile）卻開啟 Mock PSP 開關，應用程式必須於啟動階段直接 **Fail-Fast 終止啟動**並記錄明確安全錯誤，防止測試假金流誤上線。
  3. **精準故障注入能力（覆蓋 `mercato.md` 16 個失敗情境與 R1／R2）**：
     - Mock PSP 須支援依付款方式的測試代碼（不使用卡號）與測試專用 Java 控制物件精準注入下列情境，不提供 HTTP 控制端點：
       - **扣款即時成功**（一般結帳與併發測試）；
       - **刷卡明確被拒**（如餘額不足、發卡行拒付，驗證 `PENDING_PAYMENT` 保留與換卡重試 R1／R2）；
       - **扣款呼叫逾時／結果不明**（可獨立設定金流端實際是否扣款成功，驗證主動查單情境 5 與寬限期恢復情境 7／C）；
       - **Webhook 延遲送達、重複投遞（同事件 ID）、亂序到達**（如失敗通知晚於成功通知，驗證情境 6、7、8）；
       - **退款失敗**（支援設定前 N 次失敗、第 N+1 次成功，或持續失敗逾 5 次轉 `MANUAL_REVIEW`，驗證情境 11）；
       - **每日結算清單差異注入**（支援注入 `MISSING_LOCAL`、`MISSING_PSP`、`AMOUNT_MISMATCH`、`STATUS_MISMATCH` 四類異常，驗證情境 12）。

### `PAY-FR-010`：前後台查詢、PCI-DSS 最低限度隱私原則與 IAM 審計（P0 實作）

- **需求描述**：提供買家與後台營運完整且合規的金流查詢能力，並從資料庫、日誌、審計與 API 全層面落實 PCI-DSS 最低限度隱私原則與管理審計。
- **業務規則**：
  1. **買家端查詢（`ROLE_BUYER`）**：
     - 買家可依本人之 `checkoutId` 或 `paymentId` 查詢付款狀態、實付金額、幣別（`TWD`）、確認時間、非敏感卡片摘要（卡別如 `VISA` 與末四碼，若有）及關聯退款進度。
     - 嚴禁越權存取他人付款紀錄，存取非本人 `checkoutId` 或 `paymentId` 一律回傳 `404 NOT_FOUND`。
  2. **後台端查詢**：
     - 具 `payment:refund:read` 權限員工可查詢付款清單／詳情、退款清單／詳情（支援依狀態如 `MANUAL_REVIEW`、時間區間、`checkoutId` 篩選）。
     - 具 `payment:reconciliation:read` 權限員工可查詢不可變對帳報告列表、單份報告詳情與差異項目清單（支援依差異類型與處置狀態篩選）。
     - 所有後台列表查詢統一採游標分頁（參數 `size` 預設 `20`、上限 `100`，超過回 `400 INVALID_REQUEST`）。
  3. **PCI-DSS 最低限度隱私原則（Owner 2027-01-01 拍板）**：
     - 我方資料庫（`mercato_payment`）、IAM 審計紀錄、Outbox 事件、應用程式日誌（含錯誤堆疊與除錯日誌）與 API 回應**嚴禁儲存、記錄或傳輸完整卡號（PAN）、安全碼（CVV／CVC）與卡片有效期限**。
     - 我方僅允許保存金流商交易編號（`provider_transaction_id`）、卡別（如 `VISA`、`MASTERCARD`、`JCB`）與卡號末四碼（`card_last4`，可選）。
     - **嚴禁洩漏金鑰**：金流商 API Key 與 Webhook Secret 僅由安全組態／環境變數注入，嚴禁明文落庫、入版控或輸出於日誌、錯誤回應與審計明細。
  4. **強制 IAM 審計**：
     - 所有後台寫入操作——包含 **`MANUAL_REVIEW` 退款 Retry**、**線下人工結案（Mark Manual Settled）**、**手動重跑對帳**、**對帳差異人工處置標記**——皆須透過 `iam.api` 寫入不可竄改之 IAM 審計紀錄（成功操作與主交易同交易提交；業務拒絕 `403`／`404`／`409` 以獨立交易寫入 `DENIED` 審計）。

---

## 四、非功能需求（NFR）

### `PAY-NFR-001`：金融級冪等、防雙扣雙退與不變量守門

1. **全鏈路冪等保護**：
   - 買家發起付款以 `(buyer_id, checkout_id, Idempotency-Key)` 冪等；
   - 向金流商發起扣款與退款皆傳遞我方固定冪等鍵（`payment_id`／`refund_id`），吸收網路逾時重試；
   - 單次結帳唯一有效付款由 `ordering` 之 `settled_payment_id` 鎖定，多餘成功付款必自動全額退款；
   - Webhook 以 `(provider, provider_event_id)` 唯一鍵冪等去重，退款指令以 `InboxGuard` 去重；
   - 退款建立對每筆成功付款設唯一約束，杜絕重複退款。
2. **核心不變量與 CI 門檻**：嚴格守住 [`p0a-test-plan.md`](../p0a-test-plan.md) 不變量 **I4**（每個 `checkout_id` 最多一筆有效付款，其餘成功付款各有且僅有一筆退款）、**I5**（實收金額等於有效訂單金額加應退金額，含轉人工處理）與 **I7**（收斂後無卡住之 Outbox 事件，重送不改變最終結果），確保 P0a 16 項失敗情境與 R1／R2 於 CI **連續 20 次全數通過**。

### `PAY-NFR-002`：安全驗簽、環境防呆與零敏感資料外洩

1. **Webhook 安全標準**：強制 HMAC-SHA256 恆定時間驗簽與 ±5 分鐘時間戳防重放視窗，驗簽失敗一律回 `401 UNAUTHENTICATED` 並計入安全告警指標；強制金額與幣別一致核對。
2. **PCI-DSS 零敏感落盤**：資料庫欄位設計、DTO、Logback／結構化日誌與 IAM 審計白名單皆從源頭排除完整卡號、CVV、有效期限與金流密鑰，並於自動化測試納入日誌與資料庫斷言檢查。
3. **Mock PSP 環境隔離**：非 `local`／`test` 環境（含未指定 Profile）啟動時若偵測到啟用 Mock PSP，立即 Fail-Fast 拒絕啟動。
4. **一致錯誤語意**：全部 HTTP 錯誤遵循 RFC 9457 `application/problem+json`，附帶業務錯誤碼 `code` 與 `correlationId`，不回傳內部堆疊或敏感金流細節。

### `PAY-NFR-003`：可注入 `Clock` 與禁止業務 SQL `NOW()`

1. **統一應用層時間注入**：所有時間戳與視窗判定——包含 `first_confirmed_at`、Webhook ±5 分鐘時間戳防重放檢查、主動查單間隔、退款自動重試 `next_retry_at`、每日對帳目標日期與執行時間、以及 Outbox `next_retry_at`——**一律由應用層注入之 `java.time.Clock` 產生並以參數傳入**（資料庫統一存 UTC `TIMESTAMPTZ`）。
2. **嚴禁 SQL 時間函數**：所有業務查詢與更新 SQL **嚴禁使用 `NOW()`、`CURRENT_TIMESTAMP` 或資料庫時間預設值**，確保整合測試能透過可控 `Clock` 精確驗證 ±5 分鐘重放邊界、15 分鐘逾期拒收、30 分鐘寬限期與 5 次退避重試，零 `Thread.sleep` 依賴。

### `PAY-NFR-004`：可觀測性與金融告警基線

1. **端到端追蹤串聯**：全面接入 OpenTelemetry 與 Grafana LGTM（Prometheus／Mimir、Loki、Tempo），透傳 `correlationId` 與 W3C `traceparent`，並於結構化日誌與 Trace Attributes 關聯 **`checkout_id`**、**`payment_id`**、**`refund_id`**（指標標籤嚴守低基數規範，禁止放入任何交易 ID）。
2. **必備金融與安全告警規則**：
   - **Webhook 驗簽／防重放失敗（`401`）異常突增告警**（偵測偽造攻擊或金鑰設定錯誤）；
   - **Webhook 金額／幣別不符告警**（高優先級安全與帳務告警）；
   - **退款轉入 `MANUAL_REVIEW` 告警**（即時通知營運／財務介入收尾）；
   - **每日金流對帳發現任一差異（`discrepancy_count > 0`）告警**；
   - **`UNKNOWN` 付款主動查單逾最大窗口仍未決告警**；
   - **Outbox 事件轉 `FAILED` 與審計寫入失敗告警**（對齊全站第八節告警定義）。

### `PAY-NFR-005`：模組隔離、共用 `PaymentGateway` 與 P1／P2 擴充性

1. **Schema-per-Module 硬隔離**：`payment` 獨佔 `mercato_payment` Schema；嚴禁跨 Schema 建立外鍵、視圖或 `JOIN`，所有跨模組依賴規則由 `arch-tests/`（ArchUnit＋Spring Modulith）於 CI 把關。
2. **P1 無痛切換 Stripe**：透過 `PaymentGateway` 介面與 Webhook 簽章策略抽象，P1 導入 Stripe 測試模式時僅需新增實作與設定切換，零改動核心付款、退款與對帳領域邏輯。
3. **P2 拆單與演進預留**：付款核心一律綁定 `checkout_id`（`partition_key = checkoutId`）並保留 `currency` 與擴充欄位，使 P2 多賣家拆單一次付款、部分退款與獨立拆服（改走 Kafka）皆可平滑演進。

---

## 五、UML 圖表（Mermaid）

### 5.1 Use Case 圖：角色、排程、PSP Webhook 與跨模組互動

```mermaid
flowchart LR
    subgraph ACTORS["外部角色與金流商"]
        BUYER(["已登入買家 ROLE_BUYER"])
        OPS(["平台營運 OPS_ADMIN"])
        SUPER(["超級管理員 SUPER_ADMIN"])
        PSP(["外部金流商 PSP / 本機測試 Mock PSP"])
    end

    subgraph SCHEDS["背景排程"]
        SCHED_QRY(["排程：UNKNOWN 付款主動查單"])
        SCHED_REF(["排程：退款自動退避重試 最多5次"])
        SCHED_REC(["排程：每日凌晨金流對帳"])
    end

    subgraph PAY_SYS["模組六：付款與金流 payment - mercato_payment"]
        UC_PAY(("發起刷卡付款與期限內換卡重試"))
        UC_B_QRY(("買家查詢本人付款與退款狀態"))
        UC_WH(("接收 Webhook：HMAC驗簽 / 防重放 / 冪等入帳"))
        UC_POLL(("主動查詢不明交易結果並寫入 first_confirmed_at"))
        UC_REF_AUTO(("自動全額退款與 5 次重試 / 轉 MANUAL_REVIEW"))
        UC_REF_RETRY(("後台重試金流商退款 Retry"))
        UC_REF_MANUAL(("後台人工線下結案 Mark Manual Settled"))
        UC_REC_RUN(("執行每日或手動指定日期對帳產出不可變報告"))
        UC_REC_RES(("檢視對帳差異並人工標記處置備註"))
    end

    subgraph DEPS["跨模組協作邊界"]
        ORDERING(["模組 ordering - 寬限期仲裁 / settled_payment_id / 訂單結案"])
        IAM(["模組 iam - 權限點查核與不可竄改審計紀錄"])
    end

    BUYER --> UC_PAY
    BUYER --> UC_B_QRY

    PSP --> UC_WH
    UC_PAY --> PSP
    UC_POLL --> PSP
    UC_REF_AUTO --> PSP
    UC_REF_RETRY --> PSP
    UC_REC_RUN --> PSP

    SCHED_QRY --> UC_POLL
    SCHED_REF --> UC_REF_AUTO
    SCHED_REC --> UC_REC_RUN

    OPS --> UC_REF_RETRY
    OPS --> UC_REC_RUN
    OPS --> UC_REC_RES

    SUPER --> UC_REF_RETRY
    SUPER --> UC_REF_MANUAL
    SUPER --> UC_REC_RUN
    SUPER --> UC_REC_RES

    UC_PAY --> ORDERING
    UC_WH -. "mercato.payment.events.v1" .-> ORDERING
    UC_POLL -. "mercato.payment.events.v1" .-> ORDERING
    ORDERING -. "觸發全額退款" .-> UC_REF_AUTO
    UC_REF_AUTO -. "退款完成事件" .-> ORDERING
    UC_REF_RETRY -. "退款完成事件" .-> ORDERING
    UC_REF_MANUAL -. "退款完成事件" .-> ORDERING

    UC_REF_RETRY --> IAM
    UC_REF_MANUAL --> IAM
    UC_REC_RUN --> IAM
    UC_REC_RES --> IAM
```

### 5.2 State Diagram：付款與退款雙狀態機

```mermaid
stateDiagram-v2
    state "付款嘗試狀態機 (Payment)" as PAY_FSM {
        state "PENDING" as PAY_PENDING
        state "UNKNOWN" as PAY_UNKNOWN
        state "SUCCEEDED" as PAY_SUCCEEDED
        state "FAILED" as PAY_FAILED

        [*] --> PAY_PENDING : 買家於期限內發起刷卡 [綁定 checkout_id 與 Idempotency-Key]

        PAY_PENDING --> PAY_SUCCEEDED : 同步確認成功或 Webhook 入帳 [寫入不可變 first_confirmed_at 並發事件]
        PAY_PENDING --> PAY_FAILED : 刷卡明確被拒 [維持訂單 PENDING_PAYMENT, 期限內可換卡重試不延時]
        PAY_PENDING --> PAY_UNKNOWN : 呼叫金流逾時或無明確回應 [不判失敗, 進入主動查單排程]

        PAY_UNKNOWN --> PAY_SUCCEEDED : 主動查單或 Webhook 確認成功 [寫入 first_confirmed_at 交由 ordering 仲裁]
        PAY_UNKNOWN --> PAY_FAILED : 主動查單或 Webhook 確認失敗, 或送出滿 10 分鐘仍查無交易

        PAY_SUCCEEDED --> PAY_SUCCEEDED : 重複或亂序通知 [事件編號去重, 絕不倒退狀態]
        PAY_FAILED --> PAY_FAILED : 遲到舊卡失敗通知 [冪等忽略]

        PAY_SUCCEEDED --> [*]
        PAY_FAILED --> [*]
    }

    state "全額退款狀態機 (Refund)" as REF_FSM {
        state "PENDING" as REF_PENDING
        state "PROCESSING" as REF_PROCESSING
        state "SUCCEEDED" as REF_SUCCEEDED
        state "MANUAL_REVIEW" as REF_MANUAL

        [*] --> REF_PENDING : 建立全額退款 [取消 / 多餘付款 / 逾寬限期 / 寬限期缺貨]

        REF_PENDING --> REF_PROCESSING : 帶固定退款冪等鍵呼叫金流商 [首次呼叫]
        REF_PROCESSING --> REF_PROCESSING : 退款暫時失敗 [先查再送, 退避自動重試最多 5 次]
        REF_PROCESSING --> REF_SUCCEEDED : 金流商確認退款成功 [同交易發退款完成事件, 推動 CANCELLING 轉 CANCELLED]
        REF_PROCESSING --> REF_MANUAL : 首次加 5 次自動重試仍失敗 [觸發高優先級告警, 訂單維持 CANCELLING]

        REF_MANUAL --> REF_PROCESSING : 後台動作一 Retry [OPS_ADMIN 或 SUPER_ADMIN + IAM 審計]
        REF_MANUAL --> REF_SUCCEEDED : Webhook 或查詢確認金流商已退款 [同交易發退款完成事件]
        REF_MANUAL --> REF_SUCCEEDED : 後台動作二 Mark Manual Settled [限定 SUPER_ADMIN, 必填憑證單號與原因 + IAM 審計]

        REF_SUCCEEDED --> [*]
    }
```

### 5.3 Sequence Diagram：結果不明主動查單、Webhook 亂序／重複扣款自動退款與 `MANUAL_REVIEW` 收尾

```mermaid
sequenceDiagram
    autonumber
    participant Buyer as 買家前端
    participant Staff as 後台營運與超級管理員
    participant Pay as 模組 payment
    participant PSP as PaymentGateway MockPSP/Stripe
    participant Outbox as 資料庫與Outbox
    participant Ord as 模組 ordering
    participant IAM as 模組 iam 審計

    Note over Buyer,Ord: 階段一：金流逾時結果不明（UNKNOWN）主動查單與 first_confirmed_at 寬限期仲裁
    Buyer->>Pay: POST /api/v1/checkouts/{checkoutId}/payments (Idempotency-Key)
    Pay->>Ord: 驗證買家歸屬、應付金額 (TWD) 與未逾 payment_deadline_at
    Pay->>PSP: charge(paymentId, amountMinor, TWD, idempotencyKey)
    PSP-->>Pay: 網路逾時 / 結果不明
    Pay->>Pay: 標記付款為 UNKNOWN（絕不判失敗、不釋放庫存）
    Pay-->>Buyer: 202 Accepted（付款處理中，請稍候查詢）
    loop 主動查單排程（即使逾 payment_deadline_at 仍持續查詢）
        Pay->>PSP: queryPayment(paymentId)
    end
    PSP-->>Pay: 確認該筆交易已扣款成功
    Pay->>Outbox: 同交易更新 SUCCEEDED + 寫入不可變 first_confirmed_at + 發付款成功事件
    Outbox-->>Ord: mercato.payment.events.v1 (partitionKey = checkoutId)
    Ord->>Ord: 依 first_confirmed_at 對照 deadline + 30m 執行寬限期仲裁

    Note over PSP,Ord: 階段二：Webhook 驗簽防重放、亂序去重與同結帳重複扣款自動退款
    PSP->>Pay: POST /api/v1/webhooks/payments/{provider} (HMAC簽章, Timestamp, 主體內含 eventId)
    Pay->>Pay: 驗證 HMAC-SHA256 與 Clock 正負 5 分鐘視窗
    alt 驗簽失敗或超出正負 5 分鐘視窗
        Pay-->>PSP: 401 UNAUTHENTICATED（計入安全告警指標）
    else 驗簽通過
        Pay->>Outbox: 以事件編號唯一鍵去重 + 核對金額幣別一致
        alt 重複或亂序過期通知
            Pay-->>PSP: 200 OK（冪等忽略，不倒退狀態）
        else 另一筆同 checkout_id 付款亦成功（多分頁重複刷卡）
            Pay->>Outbox: 寫入第二筆 SUCCEEDED 並發布付款成功事件
            Outbox-->>Ord: CAS 檢查 checkout_sessions.settled_payment_id 已鎖定第一筆
            Ord-->>Pay: 觸發第二筆多餘付款全額自動退款
        end
    end

    Note over Staff,IAM: 階段三：全額退款失敗 5 次轉 MANUAL_REVIEW 與後台雙動作收尾
    Pay->>PSP: refund(refundId, providerTxId, amountMinor, idempotencyKey)
    PSP-->>Pay: 首次呼叫 + 5 次自動重試皆失敗
    Pay->>Pay: 退款轉 MANUAL_REVIEW 並發高優先級告警（訂單維持 CANCELLING）
    alt 動作一：金流商恢復後由 OPS_ADMIN 或 SUPER_ADMIN 執行 Retry
        Staff->>Pay: POST /api/v1/admin/refunds/{refundId}/retry
        Pay->>IAM: 驗證 payment:refund:retry 並寫入審計
        Pay-->>Staff: 202 Accepted（由背景執行緒處理）
        Pay->>PSP: 先 queryRefund()，查無或已失敗才沿用原冪等鍵 refund()
        PSP-->>Pay: 退款成功
        Pay->>Outbox: 同交易轉 SUCCEEDED + 發退款完成事件
    else 動作二：限定 SUPER_ADMIN 執行人工線下結案（Mark Manual Settled）
        Staff->>Pay: POST /api/v1/admin/refunds/{refundId}/manual-settle (憑證單號, 原因)
        Pay->>PSP: 先 queryRefund()，已退款或處理中就拒絕（409）
        Pay->>IAM: 驗證 payment:refund:manual_settle（限 SUPER_ADMIN）並同交易寫入審計
        Pay->>Outbox: 同交易轉 SUCCEEDED + 發退款完成事件
    end
    Outbox-->>Ord: mercato.payment.events.v1（退款完成）
    Ord->>Ord: CAS 推動訂單 CANCELLING 轉 CANCELLED
```

---

## 六、既有資產盤點與跨模組相依清單

### 6.1 `main` 上 `mercato-core/modules/payment` 既有檔案骨架盤點

截至 2027-01-01（`origin/main`），模組六 `payment` 僅具備專案初期建立之最小 Maven 模組與 Schema 骨架，**尚無任何業務資料表、實體程式碼、設計文件、OpenAPI 契約或擱置 PR**：

| 資產項目 | 檔案位置 | 現況摘要 |
| :--- | :--- | :--- |
| **Maven 模組設定** | `mercato-core/modules/payment/pom.xml` | 僅相依 `mercato-event-envelope` 與 `spring-modulith-api`，尚未加入 `ordering`／`iam`／`outbox-core`／jOOQ 依賴 |
| **Schema 初始化** | `mercato-core/modules/payment/src/main/resources/db/migration/payment/V1__init_schema.sql` | 僅含 `CREATE SCHEMA IF NOT EXISTS mercato_payment;`，尚未建立 `payments`、`refunds`、`payment_webhook_events`、`reconciliation_runs`、`reconciliation_reports`、`reconciliation_discrepancies`、`reconciliation_resolutions` 資料表（V2 草案見 [`design/payment.md` 2.3](../design/payment.md#23-v2-migration-草案)） |
| **模組套件與佔位介面** | `modules/payment/.../package-info.java`<br/>`modules/payment/.../api/package-info.java`<br/>`modules/payment/.../api/PaymentModuleApi.java`<br/>`modules/payment/.../internal/PaymentModuleInternal.java` | 僅為空介面與空實作類別佔位檔，無任何業務方法、控制器、`PaymentGateway` 介面或 Mock PSP 實作 |
| **設計與契約文件** | `docs/design/`、`mercato-core/contracts/openapi/` | 尚無 `docs/design/payment.md` 與 `payment` OpenAPI 契約檔；上層仲裁契約已定案於 [`ADR-0005`](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md) 與 [`docs/ordering/prd-srs.md`](../ordering/prd-srs.md) |

### 6.2 跨模組相依清單（遵循 `ADR-0001` 單向邊界）

| 互動對象 | 相依方向與介面／契約 | 用途與邊界說明 |
| :--- | :--- | :--- |
| **`ordering`** | 非同步事件 `mercato.payment.events.v1`（發出）與退款指令 `mercato.payment.commands.v1`（接收，不訂閱訂單事件；`partition_key` 皆為 `checkoutId`），以及核定之唯讀結帳查詢契約（避免循環依賴） | 1. 付款發起前檢核 `checkout_id` 歸屬、應付金額（`TWD`）與 `payment_deadline_at`<br/>2. 發布付款成功（含不可變 `first_confirmed_at`）與退款完成事件（P0 不發付款失敗事件）交由 `ordering` 仲裁與推進狀態<br/>3. 接收 `ordering` 因訂單取消、逾寬限期晚到、寬限期缺貨或 `settled_payment_id` 衝突所觸發之全額退款請求 |
| **`iam`** | `payment → iam.api`（權限點查核＋`AuditLogWriter`） | 買家 `ROLE_BUYER` 與 `ACTIVE` 狀態即時查核（買家 2 項權限點）；後台 6 項權限點把關（含限定 `SUPER_ADMIN` 之 `payment:refund:manual_settle`）；所有後台寫入操作強制寫入不可竄改之 IAM 審計紀錄（且零敏感卡號／金鑰） |
| **`outbox-core` / `event-envelope`** | `payment → libs/outbox-core`、`libs/event-envelope` | 透過 `OutboxWriter` 同交易發布 `mercato.payment.events.v1`（確保情境 9 當機不掉單），並以 `InboxGuard` 確保退款指令消費之冪等性（Webhook 用自己的唯一鍵） |
| **外部 PSP / Mock PSP** | `payment` 內部 `PaymentGateway` 介面與實作 | P0a 採可注入故障之 Mock PSP（僅限 `local`／`test` 環境啟用）；P1 無痛切換 Stripe 測試模式 |

### 6.3 給架構師 Henry（SA/SD）的關鍵收斂項目

1. **避免 `ordering ↔ payment` 循環依賴**：`payment` 發起付款時須讀取結帳金額、幣別、`buyer_id` 與 `payment_deadline_at`，同時 `ordering` 與 `payment` 需雙向傳遞付款／退款事件；請於 SA/SD 明確界定單向模組依賴（例如由 `payment` 依賴 `ordering.api` 唯讀查詢介面，而 `ordering` 透過 Outbox／Inbox 消費與發布事件，或依賴反轉介面）並確保 `arch-tests/` 零循環通過。
2. **IAM 權限點與 `SUPER_ADMIN` 保留權限擴充**：規劃以下 6 個權限點之 IAM Flyway migration 與 `Permissions` 常數：`payment:refund:read`、`payment:refund:retry`、`payment:refund:manual_settle`（須納入 `SUPER_ADMIN` 保留權限清單，禁止賦予其他角色）、`payment:reconciliation:read`、`payment:reconciliation:run`、`payment:reconciliation:resolve`；另為買家新增 `payment:own:create`、`payment:own:read`。
3. **Webhook 簽章規範與重放保護細節**：定義 P0a Mock PSP Webhook 之標準簽章 Header 格式（`X-Mercato-Timestamp` 為 epoch 秒、`X-Mercato-Signature` 為 `v1=<hex>`；事件編號放在主體內受簽章保護，不另設標頭）與待簽字串組裝格式，並確保 P1 新增 Stripe 適配器時可共用同一套防重放與金額核對管線。
4. **Mock PSP 環境 Fail-Fast 與測試控制**：設計明確的 Spring Profile／屬性開關防護（非 `local`／`test` 啟用即啟動失敗）以及供整合測試精準注入 16 個失敗情境的故障控制機制（測試代碼與 Java 控制物件，不提供 HTTP 控制端點）。
5. **不可變對帳報告與防刪改約束**：評估比照 `inventory` 流水帳與 `iam` 審計表，為對帳報告與差異加上資料庫層不可變約束；差異處置獨立存於 `reconciliation_resolutions`，只新增、不更新差異列。

---

## 七、驗收標準與錯開交棒順序

### 7.1 功能驗收標準（對應 `PAY-FR-001` ～ `PAY-FR-010`）

| 需求編號 | 驗收標準（Acceptance Criteria） |
| :--- | :--- |
| `PAY-FR-001` | 1. 付款綁定 `checkout_id`、幣別限 `TWD`（`100` 之倍數）、金額取自結帳真相且強制帶 `Idempotency-Key`；同鍵同內容重送回傳原結果不重複扣款，同鍵不同內容回 `409 IDEMPOTENCY_KEY_CONFLICT`。<br/>2. 以注入 `Clock` 推進超過 `payment_deadline_at` 後發起新付款，直接回 `409` 拒絕且確認 Mock PSP 未收到任何扣款呼叫（覆蓋 R2）。 |
| `PAY-FR-002` | 1. 模擬刷卡被拒（明確失敗）時，付款轉 `FAILED`、訂單維持 `PENDING_PAYMENT` 與庫存 `HELD`，買家於原 `payment_deadline_at` 內換卡可成功完成付款（覆蓋 R1），且原期限不被延長。<br/>2. 模擬同 `checkout_id` 兩筆不同刷卡請求皆成功扣款（情境 13），`ordering` 透過 `settled_payment_id` 鎖定第一筆，第二筆自動觸發且僅觸發一次全額退款。 |
| `PAY-FR-003` | 1. 模擬呼叫金流逾時結果不明（情境 5），付款轉 `UNKNOWN`、不判失敗且不釋放庫存；主動查單排程定期向金流商查詢。<br/>2. 逾 `payment_deadline_at` 仍不明時，訂單照常轉 `EXPIRED`，但主動查單仍持續執行；後續查出扣款成功時，寫入不可變 `first_confirmed_at` 並送交 `ordering` 走 30 分鐘寬限期仲裁。 |
| `PAY-FR-004` | 1. Webhook 簽章錯誤、篡改主體或時間戳超出注入 `Clock` 之 ±5 分鐘視窗，一律回 `401 UNAUTHENTICATED` 並遞增安全告警指標。<br/>2. 同一 Webhook 事件 ID 重複投遞或遲到亂序送達（情境 6），僅首次生效且已達終態之付款絕不倒退。<br/>3. Webhook 回報金額或幣別與本地紀錄不符時，拒絕入帳並觸發安全告警。 |
| `PAY-FR-005` | 1. 首次確認付款成功當下以注入 `Clock` 寫入不可變 `first_confirmed_at`（不受金流商時鐘或重試時間影響），並同交易寫出 `mercato.payment.events.v1`（`partition_key = checkoutId`）。<br/>2. 模擬寫入成功後中斷進程（情境 9），重啟後 Outbox 自動接續投遞不掉單；寬限期逾時、寬限期缺貨或已取消訂單皆自動觸發全額退款（情境 7、8、C）。 |
| `PAY-FR-006` | 1. 退款以獨立狀態機執行並攜帶固定退款冪等鍵呼叫金流商，單筆成功付款最多僅有一筆有效退款（守住 I4、I5）。<br/>2. 模擬金流商退款持續失敗（情境 11）：驗證首次呼叫加最多 5 次自動重試皆失敗後轉 `MANUAL_REVIEW` 並觸發告警，訂單維持 `CANCELLING`；退款成功時同交易發事件推動訂單轉 `CANCELLED`。 |
| `PAY-FR-007` | 1. `OPS_ADMIN` 與 `SUPER_ADMIN` 可對 `MANUAL_REVIEW` 退款執行 Retry（`payment:refund:retry`），金流商恢復後成功轉 `SUCCEEDED` 並推動訂單 `CANCELLING → CANCELLED`。<br/>2. 僅 `SUPER_ADMIN` 可執行線下人工結案（`payment:refund:manual_settle`），`OPS_ADMIN` 呼叫回 `403 FORBIDDEN`；缺少線下憑證單號或 `reason` 不符 trim 後 5–500 字元回 `400`；成功後轉 `SUCCEEDED`、寫入 IAM 審計並推動訂單 `CANCELLING → CANCELLED`。<br/>3. 對非 `MANUAL_REVIEW` 退款執行任一動作回 `409 INVALID_STATUS_TRANSITION`。 |
| `PAY-FR-008` | 1. 每日排程與後台手動指定日期重跑（`payment:reconciliation:run`）皆產出不可變對帳報告，同日重跑新增報告不覆寫舊報告。<br/>2. 注入四類差異（`MISSING_LOCAL`、`MISSING_PSP`、`AMOUNT_MISMATCH`、`STATUS_MISMATCH`，情境 12）皆正確分類並觸發告警；營運標記人工處置備註（`payment:reconciliation:resolve`）寫入 IAM 審計，且系統全程絕不自動改帳或自動補退。 |
| `PAY-FR-009` | 1. 透過統一 `PaymentGateway` 介面與 Mock PSP 故障注入，可自動化覆蓋 `mercato.md` 全部金流相關失敗情境（情境 5、6、7、8、9、11、12、13、C 與 R1／R2）。<br/>2. 驗證於 `prod`／`staging` Profile 或未指定 Profile 時嘗試開啟 Mock PSP，應用程式於啟動期直接 Fail-Fast 拒絕啟動。 |
| `PAY-FR-010` | 1. 買家僅能查詢本人結帳付款，存取他人紀錄回 `404 NOT_FOUND`；後台員工 Token 呼叫買家端點回 `403 FORBIDDEN`。<br/>2. 驗證資料庫、API 回應、Outbox 事件、應用程式日誌與 IAM 審計紀錄皆**零完整卡號、零 CVV、零有效期限、零金流密鑰**，僅保留交易編號、卡別與末四碼（可選）；所有後台寫入皆有完整 IAM 審計。 |

> **補充 NFR 驗收點**：P0a 16 項失敗情境與 R1／R2 於 CI 連續 20 次全數通過且不變量 I4、I5、I7 恆成立；業務 SQL 零 `NOW()`／`CURRENT_TIMESTAMP`；全部錯誤符合 RFC 9457 `application/problem+json`；Webhook `401`、`MANUAL_REVIEW`、對帳差異與 Outbox `FAILED` 告警規則完整對接 Grafana；`arch-tests/`（ArchUnit＋Spring Modulith）全數通過。

### 7.2 跨團隊錯開交棒順序

為避免架構、契約與跨模組邊界未收斂前並行造成重工，本模組採**四階段錯開交棒順序**：

| 執行順序 | 承接人／角色 | 交付目標 | 對應重點 |
| :---: | :--- | :--- | :--- |
| **Step 1（先行）** | **Henry**（SA / SD） | 模組六 SA／SD 細部設計（`docs/design/payment.md`） | 1. 依據本 PRD 與 [`ADR-0005`](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md) 設計 `mercato_payment` 完整 ERD（`payments`、`refunds`、`payment_webhook_events`、`reconciliation_runs`、`reconciliation_reports`、`reconciliation_discrepancies`、`reconciliation_resolutions`、Flyway `V2+`）、`PaymentGateway` 介面與 Mock PSP 環境 Fail-Fast 設計。<br/>2. 收斂第六節 6.3 之跨模組單向依賴（避免 `ordering ↔ payment` 循環）、6 個 IAM 權限點（含 `payment:refund:manual_settle` 保留權限）、Webhook 簽章規格與不可變對帳報告設計。 |
| **Step 2（待 SA／SD 定稿後）** | **後端團隊**（Backend） | OpenAPI Spec（`docs/api/payment-openapi.yaml`）與資料庫 Migration 草案 | 產出買家付款端點、PSP Webhook 端點、後台退款（查詢／Retry／Mark Manual Settled）與對帳（查詢／手動重跑／差異處置）完整 OpenAPI 契約、RFC 9457 錯誤碼與 DTO 規格（確認零敏感卡號欄位）。 |
| **Step 3（待 OpenAPI 定稿後）** | **Alex**（UI / UX）、**Mary**（QA）、**Dennis**（DevOps） | UI Spec、QA 測試計畫與 RTM、觀測告警規則 | - **Alex**：設計買家付款與換卡重試流程、後台 `MANUAL_REVIEW` 雙動作收尾彈窗（`SUPER_ADMIN` 權限控管、線下憑證與原因防呆）及每日對帳報告與差異處置 UI Spec。<br/>- **Mary**：以 `PAY-FR-001` ～ `PAY-FR-010` 與 `PAY-NFR-001` ～ `PAY-NFR-005` 建立 RTM，覆蓋 `mercato.md` 全部 16 個失敗情境、R1／R2、Webhook ±5 分鐘重放與驗簽、PCI-DSS 零敏感資料日誌檢查與 Mock PSP 環境 Fail-Fast。<br/>- **Dennis**：建立 Webhook `401` 安全告警、`MANUAL_REVIEW` 告警、每日對帳差異告警與 `UNKNOWN` 查單逾時告警 Grafana 規則。 |
| **Step 4（待契約與計畫就緒後）** | **後端團隊**（Backend） | 模組六分波實作與 CI 20 連過驗證 | 依 `mercato.md` 第十一節分波落地：<br/>- **Wave 1（第 8 項）**：`PaymentGateway` 介面、Mock PSP（含環境 Fail-Fast 與故障注入）、發起刷卡付款、明確失敗換卡重試、Webhook 驗簽防重放與冪等入帳、買家查詢。<br/>- **Wave 2（第 9 項）**：`UNKNOWN` 主動查單排程、不可變 `first_confirmed_at` 與 `ordering` 30 分鐘寬限期仲裁及 `settled_payment_id` 重複付款自動退款串接。<br/>- **Wave 3（第 10 項）**：獨立全額退款狀態機、首次＋5 次自動重試、`MANUAL_REVIEW` 告警與後台雙動作收尾（Retry＋限 `SUPER_ADMIN` 之 Mark Manual Settled＋IAM 審計）。<br/>- **Wave 4（第 12 項）**：每日凌晨排程與手動指定日期對帳、不可變對帳報告、四類差異分類告警與人工處置標記，並完成 16 項失敗情境 CI 20 連過驗收。 |
