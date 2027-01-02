# 付款與金流（Payment）驗收測試計畫

> **目前狀態：規劃中／尚未實測。**
> 本計畫基準為遠端 `main` 的 `c056377`（含 PRD v1.1、設計文件 `docs/design/payment.md`、OpenAPI [`docs/api/payment-openapi.yaml`](../api/payment-openapi.yaml)（PR #107 `f1bed8b`）、ADR-0017、ADR-0005 及 PR #106 三題定案補充；後端共用事件 JSON Schema 與程式碼 PAY2～PAY9 尚未交付）。需求對應與待驗範圍見[需求追蹤矩陣](qa-rtm.md)。設計文件中於拋棄式 PostgreSQL 18.7 容器執行之 SQL 實測僅供架構驗證參考，不能代替後端交付版與跨模組整合之正式驗收實測。

## 執行與紀錄

| 階段 | 環境與資料 | 執行與門檻 |
| --- | --- | --- |
| 文件核對 | 對照 [PRD §一～四、七](prd-srs.md)（v1.1）、[設計 §一～十九](../design/payment.md)、[OpenAPI 規格](../api/payment-openapi.yaml)（`f1bed8b`）、[ADR-0017](../adr/ADR-0017-payment-single-confirmation-and-mock-psp-isolation.md)、[ADR-0005](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md)、[ADR-0016](../adr/ADR-0016-checkout-lease-and-single-payment-decision.md)、[ADR-0004](../adr/ADR-0004-transactional-outbox-and-event-publisher-abstraction.md)、[ADR-0008](../adr/ADR-0008-identity-and-authorization-boundary.md)、[ADR-0001](../adr/ADR-0001-naming-schema-per-module-and-boundary-enforcement.md)、[ADR-0012](../adr/ADR-0012-jooq-data-access.md)、[mercato.md §六～十一](../mercato.md)、[P0a 測試計畫](../p0a-test-plan.md) | 核對 10 條 FR（`PAY-FR-001`～`010`）、5 條 NFR（`PAY-NFR-001`～`005`）、三項定案規則與 OpenAPI 契約（路徑、欄位、錯誤碼與篩選邊界），確認每個案例可回查來源；待 PAY1／OR1 共用事件 JSON Schema 定稿後複核事件欄位。 |
| P0a 模組與 DB 整合（PAY1～PAY8） | 隔離的 PostgreSQL 18.7（Testcontainers）、正式 Flyway（`V1`＋`V2__create_payment_tables.sql`、IAM 權限 migration、Mock PSP 獨立 `classpath:mock-psp/migration/`）、候選版 `payment`／`iam`／`ordering`（OR3 `findCheckoutForPayment`）模組、Outbox／Inbox 與多實例 Relay、兩條以上獨立 DB 連線、可注入 `Clock`、`@ActiveProfiles("test")`＋`mercato.payment.provider=mock`（`MockPspControl`）、不同權限與狀態測試帳號（買家、停權買家、`OPS_ADMIN`、`SUPER_ADMIN`、單一權限點員工）。 | 執行 PAY-QA-01～17 及 PAY-QA-18（模組內指標與日誌／Trace）之當期範圍；單靠 unit mock 無法驗收唯一約束、`guard_payment`/`guard_refund`/`prevent_mutation` Trigger、租約 `lease_token`、`SKIP LOCKED`、`REPEATABLE READ` 對帳快照、`lock_timeout`/`statement_timeout`/`transaction_timeout`、獨立交易 `REQUIRES_NEW` Mock PSP 與同交易 Outbox。硬性預期逐項符合，失敗附缺陷與重驗證據。 |
| P0a 跨模組端到端（待 `ordering` OR5／OR6、`inventory` B6、`cart` CT4） | 接入正式 `ordering` 付款裁決（OR5：`settled_payment_id`、30 分鐘寬限期與 `reacquire`、發送 `request_refund`）與取消／退款完成（OR6：`CANCELLING → CANCELLED`）、以及三份共用事件 JSON Schema（`payment-succeeded`、`payment-request-refund`、`payment-refund-completed`）雙邊驗證。 | 補驗 PAY-QA-03、04、07、08、10 中須跨模組端到端串接之子條件（雙重付款 `settled_payment_id` 自動全額退款、情境 5／6／7／8／9／10／11／12／13／A／B／C 與 R1／R2 完整閉環、OR5→OR6 升級停機順序）。 |
| P0a 整體驗收與 P0b 壓測／告警（PAY9／OR9） | CI 連續 20 輪自動化回歸（16 項失敗情境＋R1／R2）、PostgreSQL＋Grafana LGTM 全套觀測堆疊（含 Dennis 建置之付款 12 條試跑告警規則）。 | 補驗 PAY-QA-18 的 CI 20 連過、以及 12 條 LGTM 試跑告警觸發與恢復（以過期測試資料搭配真實等待驗證）。 |
| P1／P2 前端、Stripe 與演進 | P1 `StripePaymentGateway`（不支援 3D 驗證，需驗證卡轉 `FAILED` `AUTHENTICATION_REQUIRED`）、P1 上線前補上單結帳付款失敗次數上限（如 10 次）、買家前台（Nuxt）與後台（React）SPA、正式上線前財務保存期限與刪改 migration、以及 P2 3D 驗證／部分退款／多賣家撥款／拆服務改 Kafka。 | 於對應階段交付時驗收 PAY-QA-18 之 P1／P2 項目。 |

### 共用不變量、時間控制與紀錄紀律

1. **強制不變量與核心守則**：每個整合測試案例收斂後，須自動檢核 [P0a 測試計畫](../p0a-test-plan.md) 不變量 **I4、I5、I7** 與[設計 §1.3](../design/payment.md#13-必守規則)、[§17.2](../design/payment.md#172-失敗情境)：
   - **一把鍵只扣一次款**：同一 `(buyer_id, checkout_id, idempotency_key)` 僅由成功新增付款列的那個請求呼叫一次 `charge`，Mock PSP 扣款次數等於送出的付款數，逾時絕不重送扣款。
   - **沒有結果的付款一定有人在查**：所有未決付款（`PENDING`/`UNKNOWN`）不是排了 `next_query_at` 就是標記了 `review_reason`（`chk_payments_query`），絕不靜默遺漏。
   - **一筆付款最多退一次（I4、I5）**：每個 `checkout_id` 中，成功而沒有退款的付款最多一筆，其餘成功付款各有且僅有一筆全額退款（`uq_refunds_payment`）；成功付款總額等於有效訂單金額加退款金額（含 `MANUAL_REVIEW`）。
   - **I7 與單一事件**：每筆成功付款恰好寫出 1 筆 `mercato.payment.succeeded`，每筆成功退款（含人工線下結案）恰好寫出 1 筆 `mercato.payment.refund_completed`；收斂後無卡住之 `PENDING`/`FAILED` Outbox 事件（刻意注入壞訊息之測試除外），重送不改變最終結果。
   - **呼叫金流無交易、對帳絕不改帳、PCI-DSS 零敏感落盤**：呼叫 `PaymentGateway` 期間絕不持有 DB 連線或外層交易；對帳只產出不可變報告與差異，絕不改動付款／退款／訂單狀態或自動補扣補退；全系統（DB、日誌、審計、事件、錯誤回應）零完整卡號、CVV、有效期限、`paymentMethodToken`、Webhook 原文／簽章與金流密鑰。
2. **測試步驟與資料完全獨立**：每個案例、每個子步驟與每個矩陣分格皆必須使用**各自獨立的新買家帳號、獨立結帳工作階段、獨立 `Idempotency-Key` 與獨立對帳日期**（或明確還原回獨立初始狀態後再執行），絕不讓前一步的狀態變更汙染後一步的預期結果。若多輪併發迴圈透過結帳 API 建立測試用 `checkoutId`，**每輪必須換用獨立新買家**，避免同一買家 1 分鐘內超過 10 次結帳上限誤觸 `429 RATE_LIMITED`。
3. **併發斷言原則**：所有併發競態案例（同鍵 20 連線、三來源同時確認、重複 Webhook 20 連線、重複退款指令 20 連線、租約過期新舊執行者同時回報、人工結案與重試同時點擊、同日對帳 20 連線、20 人同時處置同一差異）僅斷言不變量、合法最終狀態與單一勝出，不綁定哪一方必須勝出。
4. **時間控制與條件等待**：程式內的整合測試（15 分鐘付款期限、30 秒送出前確認、10 分 30 秒查無失敗、24 小時查單上限、±300 秒 Webhook 重放視窗、退款 2 分鐘租約與 1m/5m/30m/2h/6h 退避、處理中 24 小時上限、人工結案 10 分鐘冷卻、對帳 5 分鐘租約與台北 03:00／7 天補跑／90 天手動邊界）**一律使用可注入的 `Clock`** 推進時間，非同步事件與排程收斂使用 **Awaitility** 條件等待，**嚴禁使用 `Thread.sleep`**。**適用例外**：(a) HTTP 整次呼叫 10 秒讀主體逾時測試（PAY-QA-02）依真實非同步逾時計時；(b) 接 Grafana LGTM 之 12 條告警驗證（PAY-QA-18）為實際執行的服務，其「持續 2／5 分鐘」等時間窗依真實牆上時間計算，**不適用程式內可注入 `Clock`**，改以過期測試資料搭配真實等待驗證。
5. **錯誤優先序、路徑參數邊界與紀錄紀律**：
   - 所有 HTTP 錯誤共用 PAY-QA-16 的 RFC 9457 與優先序 **`401 → 403 → 400 → 404 → 409`**（`503`/`500` 不排順序，在哪一步故障就在哪一步回應；Webhook 主體超 64 KB 則在驗簽前直接回 `413 PAYLOAD_TOO_LARGE`；**缺必填標頭／壞 JSON 同時缺權限點時不斷言 `400` 與 `403` 先後**，只確認未異動任何資料）。
   - **路徑參數非法值邊界**：測試 `{checkoutId}`、`{paymentId}`、`{refundId}`、`{runId}`、`{reportId}`、`{discrepancyId}`、`{provider}` 等路徑參數之非法值時，僅使用**能到達端點**的值（如含點號 `pay.bad`、URL 編碼空白 `pay%20bad`、65 字元字串），**不可把空字串或未編碼斜線 `/` 放進路徑參數測試**（空字串與 `/` 僅於 Request Body 欄位測試）。
   - 每次實測記錄案例 ID、commit SHA、環境版本、測試資料識別、操作者、UTC 時間、步驟、實際值、證據位置與通過／失敗／受阻判定，並以同一 `correlationId` 串聯 HTTP、DB、事件信封、審計與 LGTM 日誌／Trace。

### 付款與退款狀態機圖

對齊 [設計 §3.1](../design/payment.md#31-付款) 與 [§3.2](../design/payment.md#32-退款)：

```mermaid
stateDiagram-v2
    state "付款狀態機（Payment）" as PAY {
        [*] --> P_PENDING : 新增付款（交易一提交）
        P_PENDING --> P_SUCCEEDED : 確認成功（同交易寫 first_confirmed_at 與事件）
        P_PENDING --> P_FAILED : 明確失敗、送出前超期／逾 30s
        P_PENDING --> P_UNKNOWN : 逾時、處理中、金額不符（標記並停查）
        P_UNKNOWN --> P_SUCCEEDED : 查單或 Webhook 確認成功
        P_UNKNOWN --> P_FAILED : 明確失敗，或建單滿 10m30s 仍查無
        P_SUCCEEDED --> [*]
        P_FAILED --> [*]
    }

    state "全額退款狀態機（Refund）" as RFD {
        [*] --> R_PENDING : 收到 request_refund 指令
        R_PENDING --> R_PROCESSING : 執行緒取得 2m 租約
        R_PENDING --> R_SUCCEEDED : Webhook 確認成功
        R_PROCESSING --> R_PROCESSING : 失敗待退避重試、處理中、或租約到期接手
        R_PROCESSING --> R_SUCCEEDED : 金流商確認成功（不看租約，發 refund_completed）
        R_PROCESSING --> R_MANUAL : 第 6 次仍失敗、處理中逾 24h、金額不符、或後台重試失敗
        R_MANUAL --> R_PROCESSING : 後台 Retry（OPS/SUPER，202 交由執行緒先查再送）
        R_MANUAL --> R_SUCCEEDED : Webhook／查詢確認，或 SUPER_ADMIN 線下結案（先查再鎖）
        R_SUCCEEDED --> [*]
    }
```

## 驗收案例

下列 409 名稱均指回應的業務 `code`；所有 HTTP 錯誤共用 PAY-QA-16 的 RFC 9457 與優先序檢查。

<a id="pay-qa-01"></a>

### PAY-QA-01 發起付款正流程、輸入防卡號驗證、結帳前置資格與送出前確認

- **前提與步驟**　以下每個子項皆使用獨立買家帳號與獨立結帳單：
  1. **正常發起付款**：買家對本人待付款結帳呼叫 `POST /api/v1/checkouts/{checkoutId}/payments`（帶合法 `Idempotency-Key` 與 `paymentMethodToken: "tok_mock_success"`）。核對回傳金額、幣別與期限皆取自 `ordering.api.findCheckoutForPayment` 快照。
  2. **輸入與防卡號滲入驗證**：分別測 (a) `Idempotency-Key` 缺漏、空字串、65 字元、含空白或非法符號；(b) `paymentMethodToken` 缺漏、空字串、256 字元、含非法符號；(c) 像卡號的輸入（去掉空白與連字號後為 13～19 位數字，如 `4111 1111 1111 1111`、`4111-1111-1111-1111`、`1234567890123`）；(d) Body 夾帶多餘欄位（如 `cardNumber`、`cvc`、`amountMinor`、`buyerId`）。
  3. **結帳前置資格檢查**：分別對 (a) 不存在或非本人之 `checkoutId`；(b) `findCheckoutForPayment` 回 `DEADLINE_PASSED`；(c) `ALREADY_PAID` 以及「`ordering` 仍回 `PAYABLE` 但本地已有成功且未退款之付款」；(d) `CLOSED`（已取消）；(e) `ordering.api` 拋出一般例外與 `IllegalArgumentException`，發起付款。
  4. **送出前最後確認（TX1 提交後、呼叫 `charge` 前）**：以測試掛鉤在 TX1 提交後推進注入 `Clock`：(a) 超過 `payment_deadline_at`（測剛好 `deadline` 與 `deadline + 1ms`）；(b) 距離 `created_at` 超過 30 秒（測剛好 `30s` 與 `30s + 1ms`）。
- **預期**　(1) 回 `200 OK`（帶 `Cache-Control: no-store`、`X-Correlation-Id`），含 `paymentId`（`pay_`＋去掉連字號 UUIDv7）、`checkoutId`、`status: "SUCCEEDED"`、`amountMinor`（台幣 100 倍數）、`currency: "TWD"`、`failureCode: null`、`card: { brand: "VISA", last4: "0000" }`、`createdAt`、`confirmedAt`、`refundStatus: null`。(2) 所有非法與像卡號、多餘欄位一律回 `400 INVALID_REQUEST`，`details` 僅列欄位名稱與原因、**絕不回顯輸入值**，無 DB 寫入、無 PSP 呼叫；請求 record 的 `toString` 不含 `paymentMethodToken`。(3) 依序回 `404 NOT_FOUND`、`409 PAYMENT_DEADLINE_PASSED`（附 `details.paymentDeadlineAt`）、`409 CHECKOUT_ALREADY_PAID`、`409 CHECKOUT_CANCELLED`、`503 SERVICE_UNAVAILABLE`（`IllegalArgumentException` 經包裝絕不誤轉 `400` 或洩漏內部訊息），以上皆零 PSP 呼叫。(4) 超過 `payment_deadline_at` 回 `200`（`status: "FAILED"`、`failureCode: "DEADLINE_PASSED"`）；距離建立逾 30 秒回 `200`（`status: "FAILED"`、`failureCode: "NOT_PROCESSED"`），兩者皆零 PSP 扣款呼叫；剛好 `deadline` 與剛好 `30s` 正常送出。
- **可查證據**　200 回應與標頭快照、輸入／防卡號 400 矩陣（無回顯檢查）、5 種前置資格回應、送出前 ±1ms 邊界與 Mock `calls` 歸零紀錄。

<a id="pay-qa-02"></a>

### PAY-QA-02 同鍵冪等、20 連線併發只扣一次、名額上限與無交易呼叫金流

- **前提與步驟**　透過真實連接埠與併發屏障（barrier）：
  1. **同鍵 20 連線併發 × 20 輪**：**每輪換用獨立新買家建立結帳**（避免單一買家 1 分鐘 10 次結帳限流誤觸 `429`），由當輪買家持同一 `Idempotency-Key` 同時送出 20 筆付款請求；另於**雙應用實例**重複驗證同鍵併發。
  2. **同鍵異內容、跨買家同鍵與過期重送**：(a) 同買家同結帳以相同 `Idempotency-Key` 換不同 `paymentMethodToken` 重送；(b) 買家乙使用與買家甲相同的 `Idempotency-Key` 對本人結帳付款；(c) 原本為 `202`（`UNKNOWN`）之付款確認成功後以同鍵重送；(d) 過 `payment_deadline_at` 後以原本的 `Idempotency-Key` 重送。
  3. **名額上限與隔離**：將扣款同時名額設為預設 50（或隔離測試值如 5），占滿名額後送出第 N+1 個買家付款請求；待名額釋放後以**同一把 `Idempotency-Key`** 重試；同時驗證查單（5）、退款（5）、對帳（1）背景名額與買家名額互不阻塞。
  4. **無外層交易、連線池隔離、10 秒讀主體逾時與 `503` 扣款後故障重試**：(a) 測試程式在 `@Transactional` 內呼叫 `PaymentGateway`；(b) 將 DB 連線池設為 `2`，讓 20 個付款請求卡在金流商等待，同時由另一位買家查詢付款清單；(c) 模擬金流商立刻回傳 HTTP 標頭但主體永不結束（測試 `sendAsync` 10 秒整次上限，防 Java 25 `HttpRequest.timeout` 陷阱）；(d) 模擬 TX1 提交當下斷線；(e) **模擬資料庫在金流商扣款成功後、記錄結果（TX2）前故障回 `503 SERVICE_UNAVAILABLE`**，隨後由買家以**同一把 `Idempotency-Key`** 重試（並驗證另於查單接續後再次重送）。
- **預期**　(1) 20 輪每輪皆恰好 1 筆付款列、Mock PSP 恰好 **1 次扣款**、1 個付款成功事件；所有回應皆為 `200` 或 `202`，同輪 `paymentId` 相同且至少 1 個 `200`，零 `429`；雙實例亦僅 1 次扣款。(2) 同鍵不同內容回 `409 IDEMPOTENCY_KEY_CONFLICT`；跨買家同鍵互不影響；確認後重送由 `202` 變 `200`；過期後重送回原結果且不再扣款。(3) **明確區分 `503` 語意**：只有「金流未啟用」與「扣款名額用完（附 `Retry-After`）」才保證資料庫無新增付款列且未扣款，名額釋放後用同鍵重試成功；背景名額不拖累買家。(4) 交易內呼叫 `PaymentGateway` 立即由 `GuardedPaymentGateway` 拋例外；連線池=2 時 20 筆卡住完全不影響其他查詢；主體停滯滿 10 秒即取消轉 `Indeterminate` 回 `202`；TX1 提交斷線回 `500` 且不呼叫扣款；**資料庫於扣款成功後、記錄結果前故障（回 `503` 或降級 `202`）不代表沒有扣款**，買家以同一把 `Idempotency-Key` 重試時絕不再次呼叫 `charge`（Mock PSP 扣款次數維持 1），先回既有付款狀態（`202`）並由查單／確認流程冪等接續轉 `200 SUCCEEDED`。
- **可查證據**　20 輪併發與 Mock `calls` 統計、連線池=2 並行查詢紀錄、10 秒慢主體中止日誌、名額用完 `503` 無建列證明、扣款後 DB 故障回 `503` 同鍵重試不重扣紀錄。

<a id="pay-qa-03"></a>

### PAY-QA-03 明確失敗換卡重試、P0 無次數上限、P1 不支援 3D 驗證與雙重付款防線（對應情境 13、R1、R2）

- **前提與步驟**　以下每個子項皆使用獨立買家與獨立結帳單：
  1. **明確失敗與全部 `failureCode` 對應**：分別以 `tok_mock_declined`（`CARD_DECLINED`）、`tok_mock_insufficient_funds`（`INSUFFICIENT_FUNDS`）、不認得的代碼（`INVALID_PAYMENT_METHOD`）及測試轉接器對映 `CARD_EXPIRED`、`AUTHENTICATION_REQUIRED`（**已定案規則：P1 先不支援 3D 驗證，需驗證卡視同被拒請買家換卡**）、`PROVIDER_REJECTED` 發起付款；核對 Outbox 是否有付款失敗事件。
  2. **R1 換卡成功與 P0 無失敗次數上限（已定案規則）**：同一筆結帳於 15 分鐘期限內，連續以 12 把不同 `Idempotency-Key` 送出 `tok_mock_declined`（驗證 P0 不設次數上限，僅受 15 分鐘期限控管），第 13 次換新鍵送 `tok_mock_success`；接著補送第 1 筆舊卡的遲到失敗 Webhook。
  3. **R2 重試不延長期限**：首筆付款明確失敗後，將注入 `Clock` 推進至 `payment_deadline_at + 1ms`，以新鍵再次發起付款。
  4. **同結帳雙重付款（情境 13，跨模組端到端待 OR5）**：對同一筆 `checkoutId` 同時以兩把不同 `Idempotency-Key` 發起 `tok_mock_success`（驗證處理中付款不擋第二筆），或模擬兩筆付款皆於 `payment` 確認成功並寫出兩筆 `mercato.payment.succeeded` 送交 `ordering`。
- **預期**　(1) 明確失敗一律回 `200 OK`（非 4xx），付款狀態轉 `FAILED` 並保存正確 `failureCode`（原始金流商錯誤碼只進日誌）；**P0 不發布付款失敗事件**；訂單維持 `PENDING_PAYMENT` 且庫存維持 `HELD`。(2) 12 次失敗均正常受理不擋下，第 13 次換卡成功轉 `SUCCEEDED`；遲到舊卡失敗通知不倒退新付款或訂單狀態。(3) 超過原期限之換卡重試一律回 `409 PAYMENT_DEADLINE_PASSED` 且 Mock PSP 扣款呼叫次數為 0，原 `payment_deadline_at` 永不延長。(4) 兩筆成功付款皆發布成功事件，`ordering` 透過 `checkout_sessions.settled_payment_id` 鎖定第一筆有效付款，對第二筆發送 `request_refund`（`DUPLICATE_PAYMENT`），`payment` 僅對第二筆執行恰好一次全額自動退款，原訂單不受影響（守住 I4、I5）。
- **可查證據**　8 種 `failureCode` 對照表、12 次失敗＋第 13 次成功紀錄、R2 過期 0 呼叫證明、情境 13 雙付自動退款與 I4／I5 快照。

<a id="pay-qa-04"></a>

### PAY-QA-04 結果不明（`UNKNOWN`）主動查單排程、10 分 30 秒查無與 24 小時上限（對應情境 5、B）

- **前提與步驟**　使用可注入 `Clock` 與獨立結帳單：
  1. **逾時與處理中轉 `UNKNOWN`（情境 5）**：分別以 `tok_mock_timeout_charged`、`tok_mock_timeout_not_charged`、`tok_mock_processing_success`、`tok_mock_processing_declined` 發起付款。
  2. **查單排程節奏與批次保護**：推進 `Clock` 驗證：(a) 同步逾時 `UNKNOWN` 首次查單於 **+10 秒**；當機遺留 `PENDING` 首次查單於 **+60 秒**；(b) 間隔依前 5 分鐘每 15 秒、之後到 `deadline + 30m` 每 60 秒、之後到 24 小時每 10 分鐘遞進；(c) 準備 60 筆到期付款並鎖住其中 1 筆，驗證每輪最多 50 筆、`SKIP LOCKED` 與同時最多 5 筆背景查詢；(d) 僅查目前啟用之金流商。
  3. **「查無此交易」10 分 30 秒邊界**：對 `tok_mock_timeout_not_charged` 推進 `Clock` 至 `created_at + 10m 29.999s` 查單，再推進至 `created_at + 10m 30.000s` 查單。
  4. **逾 `payment_deadline_at` 仍持續查單**：讓 `tok_mock_processing_success` 在 `payment_deadline_at` 前維持處理中（訂單轉 `EXPIRED`），逾期後透過 `MockPspControl` 切換為成功並觸發查單。
  5. **24 小時查單上限與後續 Webhook**：讓付款持續維持處理中，推進 `Clock` 至 `created_at + 24h - 1ms` 與 `created_at + 24h` 觸發查單；停止查單後再送一筆金額相符的成功 Webhook。
  6. **背景停擺 46 分鐘恢復（情境 B）**：暫停查單排程，推進 `Clock` 46 分鐘後重啟排程。
- **預期**　(1) 同步回應皆為 `202 Accepted`（`UNKNOWN`），**絕不單憑逾時判失敗、不重送扣款、不釋放庫存**；`tok_mock_timeout_charged` 與 `tok_mock_processing_success` 經查單轉 `SUCCEEDED` 並發事件；`tok_mock_processing_declined` 轉 `FAILED`。(2) 排程時間點與 `SKIP LOCKED`／50 筆上限／5 併發精準符合。(3) `10m 29.999s` 維持 `UNKNOWN`；`10m 30s` 轉 `FAILED`（`NOT_PROCESSED`）。(4) 逾期後仍持續查單，查出成功立即寫入 `first_confirmed_at` 並發事件交 `ordering` 走 30 分鐘寬限期仲裁。(5) 滿 24 小時標記 `review_reason = QUERY_WINDOW_EXCEEDED`、`next_query_at = null`、狀態維持 `UNKNOWN` 並告警；之後收到合法成功 Webhook 仍可轉 `SUCCEEDED` 並清除 `review_reason`。(6) 停擺 46 分鐘重啟後立即補查並正確收斂。
- **可查證據**　查單節奏時間軸、10m30s 與 24h ±1ms 邊界快照、`QUERY_WINDOW_EXCEEDED` 告警與事後 Webhook 恢復紀錄。

<a id="pay-qa-05"></a>

### PAY-QA-05 Webhook HMAC-SHA256 驗簽、±300 秒防重放、安全過濾鏈與密鑰輪替

- **前提與步驟**　對 `POST /api/v1/webhooks/payments/{provider}` 逐項發送獨立請求：
  1. **標準簽章向量與原始位元組驗簽**：以[設計 §5.5](../design/payment.md#55-簽章規格) 範例（密鑰 `demo-only-not-a-real-secret`、時間戳 `1798855200`、189 位元組主體、`v1=ebd248cffa6af93b7ca22335669d8130bc7596ec1ba3f169ebbf259116a044e6`）驗證驗簽通過；接著分別修改主體 1 個位元組、以及僅重新排版 JSON 空白（語意相同但原始位元組不同）重送。
  2. **±300 秒防重放視窗**：以注入 `Clock` 測時間戳為 `now - 300s`、`now + 300s`、`now - 301s`、`now + 301s`。
  3. **全部 `401` 拒絕與錯誤一致性**：分別測缺少 `X-Mercato-Timestamp`、缺少 `X-Mercato-Signature`、重複標頭、非數字時間戳、非 `v1=<64小寫hex>` 簽章、錯誤簽章、逾視窗時間戳。
  4. **雙密鑰無停機輪替**：設定 2 把密鑰（舊＋新），分別以舊密鑰、新密鑰與第三把無效密鑰簽章送出通知。
  5. **金流商未啟用、64 KB 上限、四種通知類型必填欄位與金額／幣別成對規則**：(a) 未知或未啟用之 `{provider}`；(b) 傳送 65,536 位元組（通過）與 65,537 位元組（超限）主體，並另送一個偽造小 `Content-Length` 但實際超 64 KB 的串流主體；(c) 簽章正確但主體非合法 JSON，或缺少 `eventId`／`type`；(d) 逐一驗證四種支援通知類型缺少任一必填欄位：
     - `payment.succeeded`：必填 `paymentId`、`transactionId`、`amountMinor`、`currency`、`processedAt`；
     - `payment.failed`：必填 `paymentId`、`failureCode`（選填 `transactionId`、`amountMinor`、`currency`、`processedAt`）；
     - `refund.succeeded`：必填 `refundId`、`transactionId`（退款交易編號）、`amountMinor`、`currency`、`processedAt`；
     - `refund.failed`：必填 `refundId`、`failureCode`（選填 `transactionId`、`amountMinor`、`currency`、`processedAt`）；
     (e) 對 `payment.failed` 與 `refund.failed` 測試**只帶 `amountMinor` 缺 `currency`**、**只帶 `currency` 缺 `amountMinor`**、兩者同時省略（合法）、與兩者同時出現（合法並核對金額）；(f) 送出不支援的 `type`（僅帶 `eventId` 與 `type`）。
  6. **安全過濾鏈回歸（`EndpointAuthorizationMatrixIntegrationTest`）**：對 `/api/v1/webhooks/payments/mock` 送出 `POST`、`GET`、`HEAD`、`OPTIONS` 及子路徑 `/api/v1/webhooks/payments/mock/extra`；另對 `POST` 同時夾帶無效 `Authorization: Bearer bad-token`。
- **預期**　(1) 標準向量通過；改 1 位元組或重排 JSON 皆回 `401`。(2) ±300 秒精準通過，±301 秒回 `401`。(3) 全部驗簽失敗一律回完全相同的 `401 UNAUTHENTICATED`（不洩漏哪項失敗），不寫入 `payment_webhook_events`，遞增 `mercato_payment_webhook_rejected_total{provider,reason}`，日誌不含主體、簽章與密鑰。(4) 舊新兩把密鑰皆通過（兩把皆算完才判斷），無效密鑰回 `401`。(5) 未知／未啟用 provider 回 `404 NOT_FOUND`（指標標籤記為 `unknown`）；超 64 KB 不論 `Content-Length` 皆回 `413 PAYLOAD_TOO_LARGE`；壞 JSON、缺四種通知類型任一必填欄位、或 `amountMinor`／`currency` 僅帶其一皆回 `400 INVALID_REQUEST`、**絕不寫入 `payment_webhook_events`（不佔用 `provider_event_id` 去重表）**並告警；四種合法通知與不支援類型（具 `eventId` 與 `type`）皆回 `200 OK` 且**無回應主體**。(6) 只有 `POST /api/v1/webhooks/payments/{provider}` 放行且 `requiredRealm` 為空；其餘方法與子路徑維持買家規則；帶無效 Bearer Token 仍回 `401`。
- **可查證據**　§5.5 向量驗證紀錄、±300s/±301s 邊界表、64 KB 串流截斷紀錄、四種通知必填欄位與金額／幣別成對 400 不落庫矩陣、過濾鏈矩陣報表。

<a id="pay-qa-06"></a>

### PAY-QA-06 Webhook 冪等去重、金額／幣別核對、亂序不倒退與三來源單一確認入口（對應情境 6）

- **前提與步驟**　以下每個子項皆使用獨立付款紀錄：
  1. **事件 ID 併發去重（情境 6）**：同一個 `(provider, provider_event_id)` 以 20 條連線同時送達，重複 20 輪（驗證使用 `payment_webhook_events` 唯一鍵去重，而非僅收 UUID 的 `InboxGuard`）。另送出「同 `eventId` 但主體雜湊 `body_hash` 不同」的通知。
  2. **全部 Webhook 結果表（[設計 §5.4](../design/payment.md#54-webhook-流程)）**：逐格測試並驗證資料庫 `outcome` 與告警：(a) 正常生效（`APPLIED`）；(b) 亂序／已終態（`tok_mock_webhook_out_of_order`：成功後收到遲到失敗通知，`NO_CHANGE`）；(c) 不支援事件類型（`UNSUPPORTED`）；(d) 查無付款或退款（`TARGET_NOT_FOUND`）；(e) 金額或幣別不符（`tok_mock_webhook_amount_mismatch`，並另測「失敗通知帶錯金額」，`AMOUNT_MISMATCH`）；(f) `FAILED` 後收到成功（`SUCCESS_AFTER_FAILED`）及交易編號衝突（同付款不同交易編號、或交易編號已屬他付款，`TRANSACTION_CONFLICT`）（`CONFLICT`）；(g) 模擬 DB 故障／等鎖逾時。
  3. **三來源單一確認入口併發（100 輪）**：每輪讓同步回應、Webhook 與查單同時確認同一筆付款成功；收斂後再補送成功與失敗通知各一次。
  4. **付款狀態機 16 種轉換**：驗證確認服務與資料庫 `trg_payments_guard` 僅允許[設計 §3.1](../design/payment.md#31-付款) 合法轉換，拒絕 `SUCCEEDED`/`FAILED` 倒退與改動固定欄位。
- **預期**　(1) 20 輪每輪皆恰好 1 次 `APPLIED`、19 次重複（皆回 `200`）、1 個成功事件；同編號異內容回 `200`、不新增、不處理並告警（`body_conflict`）。(2) 結果表逐格吻合：金額不符維持 `UNKNOWN`、標記 `AMOUNT_MISMATCH`、停止自動查單、零事件並告警（之後收到金額相符的成功仍可確認並清除標記）；`SUCCESS_AFTER_FAILED` 與 `TRANSACTION_CONFLICT` 狀態不變、標記並最高優先告警、零事件；DB／等鎖逾時回 `503` 整筆回滾等金流商重送；提交後資料表絕不出現 `outcome = RECEIVED`，且絕不存通知原文。(3) 100 輪每輪恰好 1 個成功事件，**`first_confirmed_at` 與 `provider_transaction_id` 寫入後永不改變**。(4) 非法轉換一律被確認服務與 `trg_payments_guard` 拒絕。
- **可查證據**　20 輪去重與 100 輪三來源併發統計、§5.4 結果表快照、`AMOUNT_MISMATCH` 告警與後續確認紀錄、16 格狀態轉換矩陣。

<a id="pay-qa-07"></a>

### PAY-QA-07 不可變 `first_confirmed_at`、事件契約與 `ordering` 寬限期／中斷恢復協作（對應情境 7、8、9、C）

- **前提與步驟**　使用可注入 `Clock` 與獨立結帳單：
  1. **等鎖前取 `first_confirmed_at` 與不採用金流商時鐘（情境 7、8）**：以另一連線鎖住付款列 2.5 秒（未超 3 秒 `lock_timeout`），於寬限期結束前 1 秒讓 Webhook 驗簽通過並推進 `Clock` 跨過寬限期後放鎖；同時讓金流商回傳早於或晚於我方 10 分鐘的 `provider_processed_at`。
  2. **付款成功事件契約**：核對 `mercato.payment.events.v1` 之 `mercato.payment.succeeded` 欄位與 JSON Schema（`aggregateType = "payment"`、`aggregateVersion = 1`、`partitionKey = checkoutId`、`idempotencyKey = "{paymentId}:succeeded"`、Payload 含 `checkoutId`、`paymentId`、`amountMinor`、`currency`、`firstConfirmedAt`，**不含 `providerTransactionId`**）。
  3. **付款 6 大中斷點（[設計 §八](../design/payment.md#八每個中斷點的結果)，情境 9）**：逐一於獨立付款注入中斷：(a) 交易一提交前；(b) 交易一提交後、送出前；(c) 送出後金流商處理中；(d) 金流商扣款成功、交易二前；(e) 交易二提交後、Outbox 投遞前（驗證重啟不掉單）；(f) Webhook 交易中途回滾。
  4. **跨模組寬限期仲裁與恢復當機（情境 7、8、C，端到端待 OR5）**：以 `tok_mock_webhook_delayed` 與 `tok_mock_timeout_charged` 串接 `ordering` 驗證寬限期內恢復、逾寬限期自動全額退款、付款撞逾時仲裁，以及情境 C 重送事件攜帶完全相同的 `firstConfirmedAt`。
- **預期**　(1) `first_confirmed_at` 精準等於「得知結果當下（等鎖前）」之注入 `Clock` 值，不受 2.5 秒等鎖與金流商 `provider_processed_at` 影響；`provider_processed_at` 另存僅供對帳。(2) 事件與 JSON Schema 雙邊通過，每筆成功付款恰好 1 筆，不含 `providerTransactionId`。(3) 6 大中斷點全數收斂至[設計 §八](../design/payment.md#八每個中斷點的結果) 預期，無多扣、無掉單。(4) 跨模組端到端驗證情境 7、8、C 皆守住不變量 I4、I5、I7。
- **可查證據**　等鎖前後時間比對紀錄、事件 JSON 與 Schema 驗證報表、6 大中斷點收斂表、情境 7/8/C 端到端紀錄。

<a id="pay-qa-08"></a>

### PAY-QA-08 退款指令消費、先查再送、最多 5 次自動重試與事件契約（對應情境 10、11、A、B）

- **前提與步驟**　使用可注入 `Clock` 與獨立已成功付款：
  1. **退款指令消費與去重**：透過 `mercato.payment.commands.v1`（group `payment`，`EventTopics.PAYMENT_COMMANDS_V1`）投遞 `mercato.payment.request_refund`：(a) 涵蓋全部 5 種 `reasonCode`（`ORDER_CANCELLED`、`DUPLICATE_PAYMENT`、`LATE_PAYMENT`、`OUT_OF_STOCK`、`STOCK_NOT_RECOVERABLE`）；(b) 20 條連線同時投遞同一付款的退款指令（10 筆同 `eventId`、10 筆不同 `eventId`），重複 20 輪；(c) 驗證消費者於 `InboxGuard` **之前**設定 DB 逾時，且**不在消費者內呼叫金流商**；(d) 投遞壞指令（查無付款、付款未 `SUCCEEDED`、金額／幣別／結帳編號不符、不認得類型／版本／壞 JSON）與暫時性 DB 故障。
  2. **先查再送與 5 次退避重試（情境 11）**：分別以獨立付款驗證：
     - (a) `tok_mock_refund_fail_twice`：前 2 次失敗（第 0 秒、第 1 分），第 3 次（第 6 分）成功；
     - (b) `tok_mock_refund_fail_always`：依注入 `Clock` 推進至 0s、1m、6m、36m、2h36m、8h36m 共 6 次呼叫皆失敗；
     - (c) `tok_mock_refund_timeout_refunded`：第 1 次逾時但金流商已退，第 2 次先查到成功；
     - (d) `tok_mock_refund_processing`：金流商回處理中（次數退回 0），推進 `Clock` 確認**下一次仍先查而非重送退款**，每 10 分鐘查一次；另測持續處理中滿 24 小時（145 次查詢，只呼叫 1 次退款）；
     - (e) 金流商回報金額不符。
  3. **退款完成事件與跨模組（情境 10、A、B，端到端待 OR6）**：核對 `mercato.payment.refund_completed` 契約（`aggregateType = "refund"`、`aggregateVersion = 1`、`partitionKey = checkoutId`、`idempotencyKey = "{refundId}:completed"`）與 JSON Schema；驗證背景退款執行緒停擺 46 分鐘恢復（情境 B）、付款後秒取消重送指令不重複退（情境 A）、取消撞出貨僅取消勝出時退一次（情境 10）；並核對 §12.2 上線順序防線（OR5 先於 PAY5、PAY4 先於 OR5、OR6 停舊啟新）。
- **預期**　(1) 5 種原因皆正確建立全額 `PENDING` 退款；20 輪每輪恰好 1 筆退款（`uq_refunds_payment`）；壞指令一律拋 `NonRetryableEventException` 轉 `FAILED` 並告警（刻意暫停同一結帳後續指令）；DB 暫時故障由 Outbox 重試。(2) (a) 第 3 次成功並發 1 筆 `refund_completed`；(b) 滿 6 次轉 `MANUAL_REVIEW`（`auto_retry = false`）並告警，訂單維持 `CANCELLING`；(c) 先查即完成，Mock PSP 全程僅收到 **1 次** `refund` 呼叫；(d) 處理中不消耗次數且次數退回 0 後仍走先查路徑（全程僅 1 次 `refund`），滿 24 小時轉 `MANUAL_REVIEW`（`PENDING_TIMEOUT`）；(e) 金額不符立即轉 `MANUAL_REVIEW`（`AMOUNT_MISMATCH`）不重試。(3) 退款完成事件與 JSON Schema 雙邊通過，情境 10、A、B 收斂且每筆付款最多退一次。
- **可查證據**　20 輪去重統計、6 次退避時間軸與 Mock `calls` 證明、處理中退回 0 次仍先查證明、24h 145 次查詢紀錄、JSON Schema 報表。

<a id="pay-qa-09"></a>

### PAY-QA-09 退款租約（2 分鐘）前後接手、舊執行者隔離與 8 大中斷點（對應情境 9、11）

- **前提與步驟**　以下每個子項皆使用獨立退款與可注入 `Clock`：
  1. **租約到期前不可接手 vs 到期後接手**：
     - (a) **租約到期前（< 2 分鐘）**：執行者 A 取得租約並暫停，`Clock` 推進 1 分 59 秒，由執行者 B 掃描待退款清單；
     - (b) **租約到期後（≥ 2 分鐘）**：`Clock` 推進至滿 2 分鐘，執行者 B 換新 `lease_token` 接手。
  2. **租約過期後新舊執行者同時回報（50 輪）**：每輪讓舊執行者 A 失去租約後，A 與新執行者 B 分別回報成功與失敗（涵蓋兩種先後順序）；另測 A 失去租約後僅回報失敗／不明。
  3. **呼叫 `refund` 前租約過期檢查（含第一次送出與重試兩路）**：以 barrier 分別讓執行者 A 在 (a) **第一次送出（取得租約前狀態為 `PENDING`、不經 `queryRefund`）**、以及 (b) **重試路徑（`queryRefund` 返回「查無」之後）**之呼叫 `refund` 之前暫停，推進 `Clock` 超過 2 分鐘租約到期時間再放行 A。
  4. **20 執行者搶單與 8 大中斷點（[設計 §八](../design/payment.md#八每個中斷點的結果)）**：(a) 20 個執行者同時掃描同一批 `PENDING` 退款；(b) 連續當機 6 次（分「第 6 次其實已退款」與「6 次皆未送出」兩組）；(c) 逐一驗證退款 8 個中斷點；(d) 驗證退款狀態機 4×4 = 16 種轉換與 `trg_refunds_guard`；(e) 模擬 `SUCCEEDED` 後收到「人工結案後金流商成功」（`PROVIDER_SUCCESS_AFTER_MANUAL`）與「金流商成功後又失敗」（`FAILED_AFTER_SUCCESS`）。
- **預期**　(1) 租約未到期前 B 無法取得該筆退款；到期後 B 正常換新 `lease_token` 接手。(2) 50 輪不論先後，只要任一方回報成功最終必為 `SUCCEEDED` 且恰好 1 個事件（**成功不看租約**）；舊執行者寫失敗／不明一律被 `lease_token` 擋下（遞增 `lease_lost`，不覆寫進度）。(3) 送出前偵測到租約已過期即放棄，**不呼叫 `refund`、不寫資料庫**。(4) 20 執行者搶單零重複認領；連續當機 6 次組之第 7 次接手只查詢不送第 7 次退款（已退轉 `SUCCEEDED`，未送轉 `MANUAL_REVIEW`）；8 大中斷點與 16 種轉換逐格符合；兩種終態後異常均不改狀態、不再發事件、寫入對應 `review_reason` 並觸發最優先告警。
- **可查證據**　租約前後接手對照、50 輪新舊回報統計、送出前過期放棄呼叫證明、6 次當機與終態後異常告警紀錄。

<a id="pay-qa-10"></a>

### PAY-QA-10 `MANUAL_REVIEW` 退款後台雙動作收尾：Retry 與限 `SUPER_ADMIN` 人工線下結案（對應情境 11）

- **前提與步驟**　以下每個子項與矩陣分格皆使用獨立 `MANUAL_REVIEW` 退款：
  1. **動作一：重新呼叫金流商退款（`POST /api/v1/admin/refunds/{refundId}/retry`）**：
     - 由 `OPS_ADMIN` 與 `SUPER_ADMIN`（具 `payment:refund:retry`）觸發；測金流商恢復成功、金流商仍失敗、以及執行途中當機三種情境；
     - 連按兩次重試（第 2 次時狀態已是 `PROCESSING`）及對 `PENDING`/`PROCESSING`/`SUCCEEDED` 呼叫重試。
  2. **動作二：人工線下結案（`POST /api/v1/admin/refunds/{refundId}/manual-settle`）權限與輸入驗證**：
     - `OPS_ADMIN` 呼叫 vs `SUPER_ADMIN`（`payment:refund:manual_settle`）呼叫；
     - `externalReferenceNo` 測缺值、空字串、全空白、含控制字元、trim 後 2／3／128／129 Unicode 字元；`reason` 測缺值、含控制字元、trim 後 4／5／500／501 Unicode 字元（含中文與非 BMP emoji）；
     - 對 `PENDING`/`PROCESSING`/`SUCCEEDED` 呼叫線下結案。
  3. **人工線下結案前查詢金流商（6 種結果＋未滿／滿 10 分鐘邊界）**：分別模擬查詢回傳 (a) `SUCCEEDED`；(b) `PROCESSING`；(c) **未滿 10 分鐘（`last_attempt_at` 距今 `9m 59.999s`）**下分別測 `NotFound`、`AMOUNT_MISMATCH`、`UNAVAILABLE` 與 `FAILED`；(d) **滿 10 分鐘（`last_attempt_at` 距今 `10m 00.000s`）**下分別測 `NotFound`、`FAILED`、`AMOUNT_MISMATCH` 與 `UNAVAILABLE`。
  4. **防雙退核心競態（20 輪）與雙動作併發（50 輪＋固定順序 barrier）**：
     - (a) **查詢後、鎖列前插入重試並逾時回到 `MANUAL_REVIEW`**（20 輪）：員工甲執行人工結案，在 `queryRefund` 回 `NotFound` 之後、鎖定退款列之前，由員工乙觸發 Retry 且該次重試逾時後退回 `MANUAL_REVIEW`（`last_attempt_at` 已更新），再放行員工甲鎖列；
     - (b) 人工結案與後台重試同時點擊：執行 **50 輪隨機併發**，並**另外使用 `barrier` 各固定順序實測兩種勝負各一次**（Retry 先鎖列勝出、人工結案先鎖列勝出）。
- **預期**　(1) Retry 原子轉 `PROCESSING`（`auto_retry = false`、清空受理時間、同交易寫 IAM 審計）回 `202`（回應為受理後之 `AdminRefund`）；執行緒先查再送**只跑一次**，成功轉 `SUCCEEDED` 並發 `refund_completed`，失敗直接回 `MANUAL_REVIEW`（不自動重試），當機接手只查詢不再送；非 `MANUAL_REVIEW` 一律回 `409 INVALID_STATUS_TRANSITION`（`details: { currentStatus, action: "RETRY" }`）。(2) `OPS_ADMIN` 一律回 `403 FORBIDDEN`；非法憑證或原因回 `400 INVALID_REQUEST` 不截斷；非 `MANUAL_REVIEW` 回 `409`（`action: "MANUAL_SETTLE"`）。(3) (a) 順便照正常流程轉 `SUCCEEDED` 發事件並回 `409 REFUND_HANDLED_BY_PROVIDER`（`providerStatus: "SUCCEEDED"`）；(b) 回 `409`（`PROCESSING`）；(c) **未滿 10 分鐘**：`NotFound`、`AMOUNT_MISMATCH`、`UNAVAILABLE` 皆回 `409 REFUND_HANDLED_BY_PROVIDER`（`providerStatus: "RECENTLY_SENT"`），唯 `FAILED` 屬明確失敗、允許結案；(d) **滿 10 分鐘**：`NotFound`、`FAILED`、`AMOUNT_MISMATCH`、`UNAVAILABLE` 皆允許結案。允許結案時皆轉 `SUCCEEDED`（`settlement_method = "MANUAL"`）並同交易寫出 `refund_completed` 與 IAM 審計（`metadata.providerCheck` 分別記 `NOT_FOUND`/`FAILED`/`AMOUNT_MISMATCH`/`UNAVAILABLE`），回 `200 OK`；**結案 `200` 回應（`ManualSettleResult`）必包含 `providerCheck` 欄位**，但事後呼叫 `GET /api/v1/admin/refunds` 或 `GET /api/v1/admin/refunds/{refundId}` 查詢該筆退款（`AdminRefund`）時**不得包含 `providerCheck` 欄位**。(4) (a) 20 輪**全部被拒**回 `409 REFUND_HANDLED_BY_PROVIDER`（`RECENTLY_SENT`）、無事件、寫 `DENIED` 審計，徹底防範線上線下各退一次；(b) 50 輪隨機併發每輪恰好一方成功，另兩組固定順序 `barrier` 各自驗證 Retry 勝出與人工結案勝出。
- **可查證據**　Retry 202 與單次執行紀錄、6 種查詢結果與 10 分鐘 ±1ms 邊界表、結案 `200` 含 `providerCheck` vs 查詢無 `providerCheck` 對照快照、20 輪 `last_attempt_at` 防雙退全拒證明、50 輪併發統計、IAM 審計 JSON。

<a id="pay-qa-11"></a>

### PAY-QA-11 每日排程與手動對帳、不可變報告、補跑與租約（5 分鐘）接手（對應情境 12）

- **前提與步驟**　使用可注入 `Clock` 與獨立對帳目標日期：
  1. **台北營業日與午夜 ±1ms 邊界**：準備 `provider_processed_at` 落在台北時間 `23:59:59.999+08:00` 與隔日 `00:00:00.000+08:00` 的付款與退款（並讓本地 `first_confirmed_at` 與金流商時間跨過午夜以確認以 `provider_processed_at` 為準），執行當日與隔日對帳。
  2. **每日排程、失敗退避與 3 天停機補跑**：(a) `Clock` 設為台北 `02:59:59`（不跑）與 `03:00:00`（啟動）；(b) 模擬拉取失敗，確認至少隔 30 分鐘才重試、同日連續失敗 3 次觸發告警；(c) 模擬停機 3 天無報告後重啟，驗證依序由舊到新補齊最近 7 天缺漏日期。
  3. **手動重跑範圍、同日併發與分頁快照**：(a) 具 `payment:reconciliation:run` 呼叫 `POST /api/v1/admin/reconciliations/runs`，測今天、明天、昨天、90 天前、91 天前；透過 `GET .../runs/{runId}` 查詢進度；(b) 同一天 20 條連線同時啟動手動對帳，重複 20 輪（**每輪先讓金流商清單拉取卡住，等 20 個 HTTP 回應全數收齊後再放行**，避免第 1 筆過快完成導致後續變成重跑）；(c) 同一天完成第 1 版報告後手動重跑產生第 2 版；(d) 準備多頁金流商結算清單（分頁拉取），並於拉取完畢後驗證本地以 `REPEATABLE READ` 唯讀快照讀取；(e) 注入 > 10,000 筆差異。
  4. **對帳租約（5 分鐘）與中斷點**：(a) **租約到期前（< 5 分鐘）**另一執行者嘗試接手；(b) **租約到期後（≥ 5 分鐘）**新執行者從第 1 頁接手完成報告，放行舊執行者嘗試寫報告；(c) 拉取途中中斷、寫報告途中中斷。
- **預期**　(1) 歸屬日精準依台北日期與 `provider_processed_at` 切分，午夜前後零誤報。(2) 03:00 後觸發、失敗隔 ≥ 30 分鐘重試、連敗 3 次告警、停機 3 天自動由舊到新補跑。(3) 昨天至 90 天前回 `202`（含 `runId`，同交易寫審計），今天／明天／91 天前回 `400 INVALID_REQUEST`；20 輪每輪在清單放行前皆恰好 `1` 個 `202`（唯一 `RUNNING`）與 `19` 個 `409 RECONCILIATION_IN_PROGRESS`（附 `runId`）；重跑新增 `report_version = 2` 不覆寫第 1 版；> 10,000 差異轉 `FAILED`（`TOO_MANY_DISCREPANCIES`）並告警、不寫報告。(4) 租約到期前不可接手；到期後接手成功且舊執行者寫報告被拒，僅留接手者報告；拉取或寫報告中斷均不留下半份報告。
- **可查證據**　午夜 ±1ms 歸屬紀錄、03:00／30m 退避／3 天補跑紀錄、20 輪同日併發統計、租約前後接手與 >10,000 差異拒絕紀錄。

<a id="pay-qa-12"></a>

### PAY-QA-12 對帳四類差異比對（含隔日成功不誤報）、人工處置與絕不自動改帳（對應情境 12）

- **前提與步驟**　以下每個比對情境皆使用獨立對帳日期與獨立資料：
  1. **四類標準差異與零差異對照（情境 12）**：分別以 `tok_mock_recon_missing_local`、`tok_mock_recon_missing_psp`、`tok_mock_recon_amount_mismatch`、`tok_mock_recon_status_mismatch` 造出四類差異各一筆並執行對帳；另測完全一致的日期。
  2. **隔日重試成功不誤報與完整比對規則（[設計 §7.3](../design/payment.md#73-比對規則) 三張表全覆蓋）**：
     - (a) **退款第 1 天 23:50 失敗、第 2 天 00:25 重試成功**：分別測試「失敗與成功交易編號相同」與「交易編號不同」兩種情形，執行第 1 天與第 2 天對帳，並於事後重跑兩天；
     - (b) **退款先成功、隔天（或同天）又出現失敗紀錄**：分別測「失敗紀錄與成功退款為**同一交易編號**」（成功後退回）與「失敗紀錄與成功退款之**交易編號不同**」（對照組）兩種情形；
     - (c) **人工線下結案退款**：測試金流商無紀錄、金流商有失敗紀錄、與金流商有成功紀錄三種情形；
     - (d) **付款金流商失敗**：對照本地 `FAILED`（一致）、`PENDING`/`UNKNOWN`/`SUCCEEDED`（`STATUS_MISMATCH`），以及同時金額不符時（`AMOUNT_MISMATCH` 優先，一筆紀錄僅產出 1 筆差異）；
     - (e) **金流商同編號第二筆成功或不同交易編號成功**（多出筆判 `MISSING_LOCAL`）。
  3. **差異人工處置與 `reportId`／`resolved` 預設行為**：查詢 `GET /api/v1/admin/reconciliations/discrepancies` 驗證三種組合：(a) **未帶 `reportId` 且未帶 `resolved`**（只看各日期最新報告、預設 `resolved = false` 未處置）；(b) **有帶 `reportId`（含舊版本報告）且未帶 `resolved`**（應回傳該報告**全部**差異，同時包含已解決與未解決）；(c) 搭配 `resolved = true`/`false` 顯式篩選。呼叫 `POST .../discrepancies/{discrepancyId}/resolve`（`payment:reconciliation:resolve`），測 `resolutionNote` 邊界（trim 4／5／500／501 Unicode 字元、控制字元）、20 人同時處置同一筆差異、以及同日重跑第 2 版報告後未解決差異是否需重新處置。
  4. **零自動改帳驗證**：於對帳產出四類差異前後，完整比對 `mercato_payment.payments`、`refunds`、`mercato_ordering.orders` 與 Mock PSP `calls`。
- **預期**　(1) 四類差異全數精準分類，報告筆數／總額／一致數僅計成功紀錄；有差異即寫 `ERROR` 日誌並遞增 `mercato_payment_reconciliation_discrepancies_total{type}`；一致日零差異零告警。(2) (a) **退款失敗隔日成功不論交易編號相同或不同、初次或重跑，兩天皆為零差異**；(b) 成功後出現**同一交易編號**的失敗紀錄必報 `STATUS_MISMATCH`，而**交易編號不同**時依[設計 §7.3](../design/payment.md#73-比對規則) 退款失敗表第三列不算差異（零差異）；(c) 人工線下結案不算 `MISSING_PSP`、金流商失敗為一致、金流商成功為 `STATUS_MISMATCH`；(d)(e) 與[設計 §7.3](../design/payment.md#73-比對規則) 逐列完全吻合。(3) 差異清單預設行為精準符合：沒帶 `reportId` 只看各日最新報告且預設未處置；**指定 `reportId` 且沒帶 `resolved` 回傳全部（含已解決與未解決）**。非法備註回 `400`；合法處置新增不可變 `reconciliation_resolutions` 列並同交易寫審計（絕不更新 `reconciliation_discrepancies`），回 `200` 與更新後之 `Discrepancy`；20 人同時處置僅 1 人 `200`、19 人 `409 INVALID_STATUS_TRANSITION`（`details: { currentStatus: "RESOLVED", action: "RESOLVE" }`）；重跑後仍存在之差異於第 2 版重現待處置。(4) 付款、退款、訂單狀態與 Mock PSP 呼叫次數**完全零變動**，絕不自動改帳或補扣補退。
- **可查證據**　四類差異報告 JSON、隔日成功零差異（同／異編號＋重跑）對照表、`reportId` 與 `resolved` 預設行為比對表、20 人併發處置統計、對帳前後零改帳快照。

<a id="pay-qa-13"></a>

### PAY-QA-13 Mock PSP 隔離、環境防呆 Fail-Fast 與 `provider=none` 行為

- **前提與步驟**　
  1. **環境防呆 Fail-Fast**：以 Spring 啟動測試分別組合：(a) `provider=mock`＋無 active profile；(b) `provider=mock`＋`prod`；(c) `provider=mock`＋`staging`；(d) `provider=mock`＋`local,prod`；(e) 無效值 `provider=foo`；(f) 逾時設定超界（`gateway.timeout > 30s` 或 `refund.lease` 小於兩次呼叫加兩個短交易時間）；(g) `provider=mock`＋`test`／`local`／`local,test`。
  2. **`provider=none`（預設與正式／展示環境行為）**：以預設 `provider=none`（不指定 profile 與 `prod` profile 各一次）啟動，依序驗證：(a) `mercato_mock_psp` schema 不存在；(b) 呼叫發起付款、後台退款重試、人工線下結案、手動對帳、Webhook；(c) 投遞一筆退款指令至 `mercato.payment.commands.v1`；(d) 確認查單、退款執行、對帳排程未啟動。
  3. **Mock PSP 獨立交易、真實 HTTP 通知與無 HTTP 故障端點**：(a) 模擬我方交易回滾時，確認 Mock PSP `REQUIRES_NEW` 扣款紀錄依然存在；(b) 驗證 Mock 通知以隨機埠真實 `POST /api/v1/webhooks/payments/mock` 送達，且非 `2xx` 時最多重送 5 次；(c) 確認系統無任何 HTTP 故障控制端點，故障僅由 19 種 `tok_mock_*` 測試代碼與測試專用 `MockPspControl` 控制。
- **預期**　(1) (a)～(e) 一律於啟動期（`BeanFactoryPostProcessor`，早於 DB 連線與 Flyway）Fail-Fast 終止啟動，且資料庫中**完全不存在 `mercato_mock_psp` schema**；(f) 僅驗證啟動失敗（不要求早於 DB 連線或未建 Mock schema）；(g) 正常啟動並由 Mock 獨立 Flyway（`classpath:mock-psp/migration/`）建表。(2) `provider=none` 正常啟動、無 `mercato_mock_psp`；發起付款／重試／結案／手動對帳回 `503 SERVICE_UNAVAILABLE`，Webhook 回 `404 NOT_FOUND`，退款指令照常建立 `PENDING` 退款但不啟動背景排程。(3) `REQUIRES_NEW` 獨立提交驗證通過；HTTP 通知與 5 次重送生效；無 HTTP 故障端點。
- **可查證據**　7 種啟動組合結果與 `information_schema.schemata` 快照、`provider=none` 端點回應表、`REQUIRES_NEW` 回滾隔離證明。

<a id="pay-qa-14"></a>

### PAY-QA-14 前後台查詢、視野隔離、游標分頁與 PCI-DSS 零敏感資料掃描

- **前提與步驟**　建立多筆涵蓋不同狀態、標記與退款進度的獨立資料：
  1. **買家端查詢與視野隔離**：(a) 對本人尚無付款紀錄的結帳呼叫 `GET /api/v1/checkouts/{checkoutId}/payments`；(b) 對本人有 25 筆付款嘗試的結帳查詢清單；(c) 呼叫 `GET /api/v1/payments/{paymentId}` 檢視處於 `UNKNOWN`（含 `review_reason`）、`MANUAL_REVIEW` 退款與 `SUCCEEDED` 退款的付款。
  2. **後台端查詢、篩選邊界與游標分頁**：呼叫 `GET /api/v1/admin/payments`、`/{paymentId}`、`refunds`、`/{refundId}`、`reconciliations/runs/{runId}`、`reports`、`/{reportId}`、`discrepancies`，逐一測試：
     - 游標分頁：`size`（預設 20、1、100、0、101）、連續翻頁不重不漏、竄改游標或更換篩選條件沿用舊游標；
     - **`needsReview` 篩選**：分別測 `true`、`false` 與不帶。付款確認 `needsReview=true` 回 `reviewReason` 有值者；**退款確認 `needsReview=true` 同時包含狀態為 `MANUAL_REVIEW` 與有異常標記（`reviewReason` 有值，如 `SUCCEEDED` 後出現 `PROVIDER_SUCCESS_AFTER_MANUAL`／`FAILED_AFTER_SUCCESS`）兩種**，`false` 為相反條件；
     - **時間與日期區間邊界**：(a) 付款與退款清單之 `createdFrom`／`createdTo`：測試資料時間剛好等於 `createdFrom`（應**包含** `>=`）、剛好等於 `createdTo`（應**不含** `<`），以及 `createdFrom > createdTo`；(b) 對帳報告清單之 `targetDateFrom`／`targetDateTo`：測試報告日期剛好等於 `targetDateFrom` 與剛好等於 `targetDateTo`（**兩端皆含** `>=`、`<=`），以及 `targetDateFrom > targetDateTo`；
     - **差異清單與退款詳情欄位**：驗證 `reportId` 有無時 `resolved` 之預設行為（對齊 PAY-QA-12），並確認 `GET /api/v1/admin/refunds` 與 `GET /api/v1/admin/refunds/{refundId}` 回應（`AdminRefund`）**不含 `providerCheck` 欄位**；另測其餘篩選（`status`、`checkoutId`、`targetDate`、`type`）。
  3. **PCI-DSS 全鏈路零敏感資料掃描**：使用具唯一辨識特徵的假付款代碼（如 `tok_probe_pci_9876`）、假 Webhook Secret、像卡號之被拒輸入與含例外堆疊之失敗路徑跑完完整流程，事後全文搜尋：`mercato_payment` 全部 7 張表、Outbox 事件、`mercato_iam.audit_logs`、應用程式日誌（含錯誤堆疊與 `toString`）、設定物件 `toString` 與全部 API 回應。
- **預期**　(1) 無付款本人結帳回 `200` 空清單；多筆依建立時間由新到舊最多回 20 筆；買家端**絕不出現** `MANUAL_REVIEW`（只顯示 `PROCESSING`／`COMPLETED`）、`review_reason`、`attemptCount`、`nextAttemptAt`、`providerTransactionId`、`externalReferenceNo`、`manualReason`、`settledBy`、`buyerId`。(2) 後台完整呈現對應欄位且 `AdminRefund` **不含 `providerCheck`**；`needsReview` 對退款精準涵蓋 `MANUAL_REVIEW` 與 `reviewReason` 有值兩類；`createdFrom` 含／`createdTo` 不含、`targetDateFrom`／`targetDateTo` 兩端皆含，起始晚於結束一律回 `400 INVALID_REQUEST`；所有查詢回應皆帶 `Cache-Control: no-store`；非法 `size`／竄改或錯綁游標回 `400 INVALID_REQUEST`。(3) 全鏈路掃描完整卡號、CVV、有效期限、`tok_probe_pci_9876`、Webhook 原文／簽章、API Key／Webhook Secret **全數零命中**；`card_brand` 與 `card_last4` 僅出現於 DB 與 API 回應，絕不出現在 Outbox 事件、IAM 審計與日誌。
- **可查證據**　買家 vs 後台回應欄位對照表（含 `AdminRefund` 無 `providerCheck`）、`needsReview` 與時間／日期區間邊界測試表、分頁與篩選測試表、全鏈路 PCI-DSS 零命中掃描報告。

<a id="pay-qa-15"></a>

### PAY-QA-15 雙 Realm 權限點隔離、保留權限、停權雙模式與 IAM 審計交易一致性

- **前提與步驟**　
  1. **IAM Migration 與權限保護**：驗證 `iam/V<下一號>__add_payment_permissions.sql` 可重複執行不失敗；核對 8 個新權限點、`TokenRolePermissions`、`AuditFieldFilter`（新增 `refund`、`reconciliation_run`、`reconciliation_discrepancy` 三組白名單）；測試 `RoleAdminService`：(a) 嘗試將保留權限 `payment:refund:manual_settle`（保留權限總數由 5 變 6）指派給自訂員工角色；(b) 嘗試將買家專用權限 `payment:own:create`／`payment:own:read` 指派給自訂員工角色。
  2. **15 支認證端點 × 身分權限矩陣（每格獨立請求）**：
     - 未登入／無效／過期 Token；
     - **停權／非 `ACTIVE` 買家分別於 `database` 與 `token` 兩種授權模式測試**，以及停用員工；
     - 買家分別缺少 `payment:own:create`、`payment:own:read`；
     - 員工 Token（`mercato-staff`）呼叫 3 支買家端點；買家 Token（`mercato-buyer`）呼叫 12 支後台端點；
     - 單一權限點員工逐一驗證 6 個後台權限點（`payment:refund:read`、`retry`、`manual_settle`、`payment:reconciliation:read`、`run`、`resolve`）以及 `OPS_ADMIN`／`SUPER_ADMIN`。
  3. **買家防 IDOR**：買家乙以買家甲之 `checkoutId` 或 `paymentId` 呼叫發起付款、結帳付款清單與單筆付款詳情。
  4. **後台 IAM 審計交易一致性**：對全部 4 項後台寫入（`PAYMENT_REFUND_RETRY`、`PAYMENT_REFUND_MANUAL_SETTLE`、`PAYMENT_RECONCILIATION_RUN`、`PAYMENT_DISCREPANCY_RESOLVE`）各測成功、業務拒絕 `404`/`409`、`400`、讀取查詢，以及注入 `AuditLogWriter` 失敗。另驗證買家、排程、執行緒與 Webhook 自動動作不寫審計。
- **預期**　(1) Migration 可重跑；指派 `payment:refund:manual_settle` 回 `409 RESERVED_PERMISSION`；指派買家專用 `*:own:*` 權限給員工角色回 `400 INVALID_REQUEST`。(2) 未登入回 `401 UNAUTHENTICATED`；**停權買家於 `database` 模式立即回 `403 ACCOUNT_NOT_ACTIVE`，於 `token` 模式最慢於 Access Token 到期後失效**；停用員工回 `403 ACCOUNT_NOT_ACTIVE`；缺權限或跨 Realm 一律回 `403 FORBIDDEN`。(3) 買家乙存取買家甲資源一律回 `404 NOT_FOUND` 且零變動。(4) 成功寫入與業務資料**同交易**寫入審計（注入審計失敗時業務資料一併回滾），前後狀態與 `metadata` 精準符合[設計 §13.2](../design/payment.md#132-審計) 白名單；`404`/`409` 回滾後以獨立交易寫 `DENIED`（`metadata` 加 `code`、`currentStatus`）；`400`、查詢、買家、排程與 Webhook 皆不寫審計。
- **可查證據**　15 端點 × 身分權限矩陣、`database`/`token` 停權對照、角色防呆 409/400 紀錄、審計 JSON 與回滾證明。

<a id="pay-qa-16"></a>

### PAY-QA-16 RFC 9457 錯誤契約、優先序、路徑參數邊界、等鎖逾時與無死鎖保證

- **前提與步驟**　各子項使用獨立資料：
  1. **RFC 9457 與錯誤碼全覆蓋（逐字對齊[設計 §11.4](../design/payment.md#114-錯誤碼)）**：逐一觸發全部錯誤碼——`401 UNAUTHENTICATED`、`403 FORBIDDEN`、`403 ACCOUNT_NOT_ACTIVE`、`400 INVALID_REQUEST`、`404 NOT_FOUND`、**7 種 `409`**（`IDEMPOTENCY_KEY_CONFLICT`、`PAYMENT_DEADLINE_PASSED`、`CHECKOUT_ALREADY_PAID`、`CHECKOUT_CANCELLED`、`INVALID_STATUS_TRANSITION`、`REFUND_HANDLED_BY_PROVIDER`、`RECONCILIATION_IN_PROGRESS`）、`413 PAYLOAD_TOO_LARGE`、`503 SERVICE_UNAVAILABLE`、`500 INTERNAL_ERROR`——並測試多錯誤組合：(a) 未登入＋非法輸入；(b) 跨 Realm／缺權限＋非法輸入；(c) **缺必填標頭／壞 JSON 同時缺權限點**；(d) 非法路徑參數＋不存在資源；(e) 不存在資源＋非法狀態操作。
  2. **路徑參數非法值邊界**：針對 `{checkoutId}`、`{paymentId}`、`{refundId}`、`{runId}`、`{reportId}`、`{discrepancyId}`、`{provider}`，僅測試**能到達端點之非法值**（含點號如 `pay.bad`、URL 編碼空白如 `pay%20bad`、65 字元字串；**不以空字串或未編碼斜線 `/` 測路徑參數**）。
  3. **DB 逾時（3s／5s／10s）與連線中斷還原**：以獨立 DB 連線持鎖不放，分別對確認付款、Webhook、退款消費者（確認於 `InboxGuard` 前以 `set_config(..., true)` 設定）、退款回報與對帳寫報告測試 `lock_timeout = 3s`、`statement_timeout = 5s`、`transaction_timeout = 10s`（驗證整筆逾時中斷連線時仍還原原本錯誤碼）。
  4. **鎖順序無死鎖驗證**：20 條連線對同一批付款、退款與對帳隨機執行 1,200 次混合操作，重複 3 輪。
- **預期**　(1) 全部錯誤為 `application/problem+json`，含 `code`、`correlationId`、`Cache-Control: no-store`，`500` 不洩漏內部細節；優先序嚴格遵守 **`401 → 403 → 400 → 404 → 409`**，`503`/`500` 不排順序；缺必填標頭／壞 JSON 同時缺權限點時**不斷言 `400` 與 `403` 先後**，只確認未異動任何資料。(2) 依 [`docs/api/payment-openapi.yaml`](../api/payment-openapi.yaml) 規格，上述 7 個路徑參數之可達非法格式值均由端點回 **`404 NOT_FOUND`**。(3) 等鎖逾 3 秒（`55P03`）回 `503 SERVICE_UNAVAILABLE` 且零變更（扣款已送出而交易二失敗例外回 `202` 或 `503`，均由同鍵重試冪等接續不多扣）；整筆 10 秒逾時正確還原錯誤。(4) 3 輪共 3,600 次混合操作零 PostgreSQL 死鎖（`40P01` = 0）與零等鎖逾時。
- **可查證據**　全部 15 種錯誤碼與複合錯誤 RFC 9457 對照表、路徑非法值回應表、3s/5s/10s 逾時紀錄、3 輪壓測死鎖計數（0）。

<a id="pay-qa-17"></a>

### PAY-QA-17 資料模型約束（V2 Migration）、不可刪改 Trigger、零 SQL `NOW()` 與模組邊界（`arch-tests`）

- **前提與步驟**　
  1. **V2 Migration 與約束矩陣**：於全新 PostgreSQL 18.7 依序套用 `V1` 與 `V2__create_payment_tables.sql`，直接對 `mercato_payment` 逐一注入非法資料：
     - 唯一約束（`23505`）：`uq_payments_key`、`uq_payments_provider_transaction`、`uq_refunds_payment`、`uq_refunds_provider_refund`、`pk_payment_webhook_events`、`uq_reconciliation_runs_running`、`uq_reconciliation_reports_run`、`uq_reconciliation_reports_version`、`uq_reconciliation_discrepancies_line`。
     - 複合外鍵與延遲約束（`23503`／Trigger）：建立部分金額或不同結帳／幣別之退款（`fk_refunds_payment`）、寫入報告時差異列數與 `discrepancy_count` 不符（`trg_reconciliation_reports_complete`）、報告完成後事後補插差異列（`line_no BETWEEN 1 AND discrepancy_total`）。
     - 29 個 CHECK 約束（`23514`，含可為空欄位之 NULL 組合驗證）：台幣非 100 倍數、`chk_payments_succeeded`、`chk_payments_query`、`chk_refunds_schedule`、`chk_refunds_settlement`、`chk_reconciliation_discrepancies_snapshots` 等。
     - **第一版不刪除與不可變 Trigger（已定案規則）**：對 `payments`、`refunds` 執行 `DELETE`、`TRUNCATE`；對 `reconciliation_reports`、`reconciliation_discrepancies`、`reconciliation_resolutions` 執行 `UPDATE`、`DELETE`、`TRUNCATE`；透過 SQL 直接對未成功付款建退款或改動 `amount_minor`、`first_confirmed_at` 等固定欄位（`guard_payment`、`guard_refund`）。
  2. **零 SQL `NOW()` 與可注入 `Clock`**：檢視 **`payment` 模組全部業務 SQL 與 `mercato_payment` 資料表定義**，確認無 `NOW()`/`CURRENT_TIMESTAMP` 且所有時間欄位無資料庫 `DEFAULT`，寫入時間完全等於應用層注入 `Clock` 之 UTC 值。
  3. **模組邊界（`arch-tests`）與查詢效能索引**：執行 `arch-tests/`（ArchUnit＋Spring Modulith），另於 50 萬筆付款／5 萬筆退款資料量執行 `EXPLAIN ANALYZE` 檢核 `idx_payments_query_due`、`idx_refunds_due`、`idx_payments_checkout`、`idx_*_created`、`idx_*_processed`。
- **預期**　所有非法寫入分別遭 `23505`、`23514`、`23503`、`guard_*`、`check_report_complete` 或 `prevent_mutation` Trigger 拒絕。`payment` 業務 SQL 與 `mercato_payment` 資料表零 `NOW()`/`CURRENT_TIMESTAMP` 與預設時間值。`arch-tests/` 全綠：獨佔 `mercato_payment` Schema、無跨 Schema FK／JOIN／View、`payment` 僅依賴 `ordering.api`（限 `findCheckoutForPayment`）、`iam.api`、`outbox-core`、`event-envelope`（不依賴 `inventory`/`catalog`/`cart`），且 `payment` 內除 `mockpsp` 外無套件依賴 `payment.internal.mockpsp`。50 萬筆基準下核心查詢計畫皆走指定索引（耗時僅留作紀錄，不當成通過門檻）。
- **可查證據**　Flyway 執行紀錄、DB 約束／Trigger 錯誤碼矩陣、`payment` 業務 SQL 靜態零 `NOW()` 報告、`arch-tests` 報表與 `EXPLAIN ANALYZE` 計畫。

<a id="pay-qa-18"></a>

### PAY-QA-18 可觀測性指標、LGTM 12 條試跑告警、CI 20 連過與後續階段驗收（P1／P2）

- **前提與步驟**　分為三階段執行：
  1. **模組內指標與日誌／Trace（PAY4～PAY8 可測）**：檢查應用啟動時全部付款**計數器**以 0 註冊（**秒數與時間戳 Gauge 不適用歸零註冊**）；依序觸發請求、確認、人工標記、金流呼叫耗時、名額使用、Webhook 成功與 401 拒絕（含未知 provider 映射為 `unknown`）、退款結果、背景工作健康與失敗、對帳差異與缺報天數；驗證 4 個狀態類指標（`mercato_payment_oldest_unresolved_seconds`、`mercato_payment_refunds_manual_review`、`mercato_payment_oldest_refund_seconds`、`mercato_payment_reconciliation_missing_days`）30 秒快取與查詢失敗回 NaN。核對 `/actuator/prometheus`、Loki 日誌與 Tempo Trace。
  2. **LGTM 12 條試跑告警與 CI 20 連過（PAY9／OR9，待 Dennis 建置 Grafana 告警規則）**：
     - 於實際服務＋Grafana LGTM 環境驗證全部 **12 條試跑告警**（[設計 §十四](../design/payment.md#十四觀測)）：(1) 可能重複收款或退款（`TRANSACTION_CONFLICT`/`SUCCESS_AFTER_FAILED`/`PROVIDER_SUCCESS_AFTER_MANUAL`/`FAILED_AFTER_SUCCESS` 5 分鐘 ≥ 1，最優先）、(2) **金額不符或通知無法處理**（`AMOUNT_MISMATCH`，或 `mercato_payment_webhooks_total` 的 `result` 為 `body_conflict`、`not_found`、`malformed` 5 分鐘 ≥ 1，最優先；**四種觸發來源各驗一次**）、(3) 付款事件或指令失敗（兩個 topic `FAILED` 5 分鐘 ≥ 1，最優先）、(4) 退款轉人工（5 分鐘 ≥ 1）、(5) 查單到期（`QUERY_WINDOW_EXCEEDED` 5 分鐘 ≥ 1）、(6) 對帳差異（5 分鐘 ≥ 1＋`ERROR` 日誌）、(7) 對帳缺報告（缺 ≥ 1 天且過台北 12:00，或同日連敗 3 次）、(8) Webhook 驗簽失敗（5 分鐘 ≥ 20，或 15 分鐘 > 10% 且 ≥ 5 筆）、(9) 金流商異常（扣款 `indeterminate` 5 分鐘 > 10% 且 ≥ 20 筆）、(10) 名額不足（使用中 ≥ 45 持續 2 分鐘）、(11) 背景工作停擺（查單或退款 > 5 分鐘無成功）、(12) 付款 5xx（5 分鐘 > 1% 且請求數 ≥ 100）。**時間窗驗證規則**：告警持續 2／5 分鐘等條件**不適用程式內可注入 `Clock`**，一律以過期測試資料搭配真實等待驗證觸發與恢復。
     - CI 執行全部 16 項失敗情境與 R1／R2 **連續 20 次全數通過**（每輪檢核 I4、I5、I7 與本模組不變量）。
  3. **P1／正式上線前／P2 演進**：
     - **P1 Stripe 與前台／後台 SPA**：切換 `StripePaymentGateway`（核心不改；**P1 不支援 3D 驗證**，`error_on_requires_action=true` 視同被拒轉 `FAILED` `AUTHENTICATION_REQUIRED`；驗證 Stripe 冪等鍵重播 `500` 處理評估；Mock 資料不與正式庫混用）；**P1 上線前補上單次結帳付款失敗次數上限（如 10 次）**防盜刷測卡；驗證 Nuxt 買家頁（每次按付款換新鍵、斷線/`500`/`503` 重試用原鍵、`202` 輪詢禁顯示重付鈕、以 `paymentDeadlineAt` 倒數、只見退款處理中／已退款）與 React 後台頁（人工結案警告與 `providerStatus` 說明、提醒勿填卡號個資、對帳差異處置與匯出）。
     - **正式上線前**：依會計與稅務規定訂出付款、退款、對帳紀錄保存期限，並以 migration 調整不刪除 Trigger 與歸檔流程。
     - **P2 演進**：3D 驗證（新狀態與跳轉）、部分退款（調整 `uq_refunds_payment` 與累計上限）、多賣家撥款分帳表、拆服務後 `findCheckoutForPayment` 遠端逾時回 `503` 與 Kafka 切換。
- **預期**　全部**計數器**啟動以 0 註冊、交易提交後遞增（秒數與時間戳 Gauge 不適用歸零註冊），且全部指標**不含** `paymentId`/`refundId`/`checkoutId`/`buyerId`/`transactionId` 等高基數標籤：
  - `mercato_payment_requests_total{result}`、`mercato_payment_confirmations_total{source,result}`、`mercato_payment_reviews_total{reason}`、`mercato_payment_gateway_calls_seconds{provider,operation,outcome}`、`mercato_payment_charge_permits_in_use`
  - `mercato_payment_webhooks_total{provider,result}`、`mercato_payment_webhook_rejected_total{provider,reason}`、`mercato_payment_refunds_total{result}`
  - `mercato_payment_oldest_unresolved_seconds`、`mercato_payment_refunds_manual_review`、`mercato_payment_oldest_refund_seconds`、`mercato_payment_job_last_success_epoch_seconds{job}`、`mercato_payment_job_failures_total{job}`
  - `mercato_payment_reconciliation_discrepancies_total{type}`、`mercato_payment_reconciliation_missing_days`、`mercato_outbox_failed_total{topic}`。
  Loki／Tempo 可依 `correlationId`、`traceparent`、`checkout_id`、`payment_id`、`refund_id` 串聯完整事件鏈；12 條試跑告警正確觸發與恢復；CI 20 連過全綠；P1／P2 不破壞 P0 不變量與 PCI-DSS 防護保證。
- **可查證據**　`/actuator/prometheus` 快照、Loki／Tempo 關聯查詢、Grafana 12 條告警截圖、CI 20 連過紀錄、P1／P2 實測紀錄。

## 規格差異與依據

1. **已定案三項產品規則（Owner 2027-01-02，對齊 [設計 §18.3](../design/payment.md#183-已定事項) 與 PR #106）**：
   - **P1 先不支援 3D 驗證**：需要驗證的卡視同被拒，付款轉 `FAILED`（`AUTHENTICATION_REQUIRED`），請買家換卡；支援 3D 驗證留待 P2 或之後（需新增付款狀態與前端跳轉）。對應 PAY-QA-03、18。
   - **P0 不限制付款失敗次數**：由 15 分鐘 `payment_deadline_at` 控管；P1 上線前補上單結帳失敗上限（如 10 次）防盜刷測卡。對應 PAY-QA-03、18。
   - **付款、退款與對帳紀錄第一版不刪除**：由資料庫 `prevent_mutation` Trigger 禁止 `DELETE`/`TRUNCATE`；正式上線前再依會計與稅務規定訂出保存期限並以 migration 調整。對應 PAY-QA-17、18。
2. **設計與 PRD v1.1 對齊事項（對齊 [設計 §18.1](../design/payment.md#181-與-prd-的差異) 與 [ADR-0017](../adr/ADR-0017-payment-single-confirmation-and-mock-psp-isolation.md)）**：
   - P0 付款失敗只留本地紀錄，不發布付款失敗事件；付款成功事件不含 `providerTransactionId`。對應 PAY-QA-03、07。
   - Webhook 去重使用 `(provider, provider_event_id)` 唯一鍵（金流商編號為字串，`InboxGuard` 只收 UUID，故 `InboxGuard` 僅用於退款指令消費者），且事件編號置於受簽章保護的主體內（無 `X-Mercato-Event-Id` 標頭）。對應 PAY-QA-05、06、08。
   - 退款每次重試前必先 `queryRefund` 再 `refund`（以取得租約前狀態是否為 `PENDING` 判斷第一次送出，絕不用 `attempt_count`）；後台重試改採非同步 `202` 交由執行緒執行一次；人工線下結案前先查金流商，鎖列後再次核對狀態與 `last_attempt_at` 防雙退。對應 PAY-QA-08、09、10。
   - 對帳差異處置獨立存於 `reconciliation_resolutions`（只新增不更新差異列），同日重跑以 `uq_reconciliation_runs_running` 防重疊（回 `409 RECONCILIATION_IN_PROGRESS`，不需 `Idempotency-Key`）；Mock PSP 僅以測試代碼與 Java `MockPspControl` 注入故障，不提供 HTTP 控制端點；總計新增 8 個 IAM 權限點（含買家 2 個與保留權限 `payment:refund:manual_settle`）。對應 PAY-QA-11、12、13、15。
