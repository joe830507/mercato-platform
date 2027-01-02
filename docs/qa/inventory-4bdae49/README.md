# 模組三／五：結帳後庫存與購物車跨事件追蹤補驗紀錄（`4bdae49`）

2027-01-02 UTC，QA 獨立補驗。驗收目標為 PR `#123`（`4bdae49`：`feat(ordering): OR4a 結帳核心、冪等租約與庫存補償`），實際執行基準為 `origin/main` 最新提交 `2b0696fdebade91febd977de3faaac298a28eec6`（已包含 `4bdae49` 與買家查詢 `837dce9`）。前置驗收紀錄見 [705d790 整體驗收紀錄](../inventory-705d790/README.md)｜[c7a76a3 跨事件追蹤重驗紀錄](../inventory-c7a76a3/README.md)｜[驗收計畫](../../inventory/qa-test-plan.md)｜[需求追蹤矩陣](../../inventory/qa-rtm.md)

**結論：本輪 5 項實測項目（正式結帳 API 下單、購物車扣減跨事件 Trace 與精準扣減、庫存同步預留與帳實核對、同 `Idempotency-Key` 重送冪等、收件人個資抽查）就實際可觸發之正常結帳流程皆通過、無程式缺陷、無個資外洩，亦無 Flyway checksum 異常；因購物車消費者正常流程不輸出日誌，「購物車背景處理失敗或重試時的日誌對回原請求」本輪未實測。**
- **已由正式結帳 HTTP API 實機驗證通過**：
  - 透過正式買家流程與 `POST /api/v1/checkouts` 建立真實訂單後，Tempo 同一條 Trace 同時呈現原結帳 HTTP 請求（`SPAN_KIND_SERVER` `http post /api/v1/checkouts`、`SPAN_KIND_INTERNAL` `secured request`）與背景購物車消費者 `OrderEventConsumer`（`SPAN_KIND_CONSUMER` `process mercato.order.events.v1`），且購物車已完成精準扣減（部分扣減與全數扣減移除）。
  - 結帳同步庫存預留（`InventoryModuleApi.reserve`）於同一個結帳請求 Trace 內完成，`available_qty`／`reserved_qty`、預留紀錄（`HELD`）與 `RESERVE` 流水帳（含 `correlation_id`）皆一致，帳實核對 SQL 為 0 筆異常；正常結帳不額外發送 `mercato.inventory.commands.v1`。
  - 以相同 `Idempotency-Key` 重送 `POST /api/v1/checkouts` 回傳既有訂單結果，未產生第二筆 `outbox_events`、未重複扣減庫存或購物車。
  - 使用合成收件人姓名、手機、地址下單後，實查 Loki、應用 stdout、Tempo（查詢上限 100 條，含結帳與重送這兩條）與 `outbox_events.payload`，均為 0 筆個資外洩。
- **明確未驗項目（不以測試指令模擬或讀程式推論替代實測）**：
  1. **購物車背景處理失敗或重試時的日誌對回原請求**：未驗（正常結帳成功流程中 `OrderEventConsumer` 無日誌輸出；同一套 `OutboxRelay` 失敗路徑已於 `c7a76a3` 以搜尋消費者驗證過）。
  2. **付款成功後庫存確認扣減（`mercato.inventory.commit_reservation`）**：未驗，等對應功能（待模組六 `payment` 付款成功回呼 API 上線）。
  3. **寬限期內付款重取預留（`mercato.inventory.reacquire_reservation`）**：未驗，等對應功能（待模組六 `payment` 與逾時併發仲裁端到端流程上線）。
  4. **訂單取消庫存回補（`mercato.inventory.cancel_restock`）**：未驗，等對應功能（待模組五 `ordering` 取消訂單 HTTP API 上線）。
  5. **15 分鐘未付款逾時釋放（`mercato.inventory.release_reservation`）與 45 分鐘孤兒預留掃描（正式 `CheckoutOrderLookup` 啟用）**：未驗，等對應功能（待正式付款／逾時／孤兒掃描整合驗收階段補驗）。

本紀錄已全面去敏，不含任何真實密碼、Token、密鑰或個人資料。

---

## 一、隔離測試環境與取樣設定

- **建置**：於基準 `2b0696f`（含 PR `#123` 提交 `4bdae49`）執行 `mvnw.cmd -f mercato-core/pom.xml -pl app -am -DskipTests package` 產出 `mercato-app-0.1.0-SNAPSHOT-exec.jar`（JDK `25.0.4.1`）。
- **完全隔離 Docker Compose 堆疊（專案名 `qachktr`）**：
  - 獨立容器：`qachktr-postgres`（`postgres:18.7-alpine`）、`qachktr-redis`（`redis:7-alpine`）、`qachktr-keycloak`（`quay.io/keycloak/keycloak:26.8.4`）、`qachktr-otel-lgtm`（`grafana/otel-lgtm:0.44.0`）。
  - 獨立網路 `qachktr_default` 與獨立資料卷 `qachktr_qachktr-postgres-data`、`qachktr_qachktr-redis-data`、`qachktr_qachktr-keycloak-data`；所有連接埠僅綁定 `127.0.0.1` 且完全避開 `8080` 與本機既有 `mercato-*` 預設埠（應用 `28895`、PostgreSQL `25436`、Redis `26383`、Keycloak `28185`/`29005`、Grafana `23005`、Loki `23105`、Tempo `23205`、Prometheus `29095`、OTLP `24323`/`24324`）。
- **追蹤與取樣設定**：
  - `MANAGEMENT_TRACING_SAMPLING_PROBABILITY=1.0`（100% 全取樣匯出至 Tempo）。
  - `MERCATO_OTLP_TRACES_ENDPOINT=http://127.0.0.1:24324/v1/traces`、`MERCATO_OTLP_LOGS_ENDPOINT=http://127.0.0.1:24324/v1/logs`、`MERCATO_OTLP_METRICS_ENDPOINT=http://127.0.0.1:24324/v1/metrics`。
  - `MERCATO_AUTHORIZATION_SOURCE=token`，透過隔離 `qachktr-keycloak` 取得本機開發管理員與買家帳號之 JWT 呼叫正式 API。
- **Flyway 檢查**：啟動時所有模組 Flyway migration（含 `mercato_cart`、`mercato_catalog`、`mercato_iam`、`mercato_inventory`、`mercato_ordering`、`mercato_outbox`、`mercato_payment`、`mercato_search`）正常完成（`Started MercatoApplication in 5.143 seconds`），`/actuator/health` 回傳 `UP`，無任何 checksum 不符或錯誤。

---

## 二、5 項必驗條件逐項實測證據（Tempo／Loki／DB／stdout）

執行時間：2027-01-02 `12:31` UTC。

### 條件 1：正式結帳 API 下單

全程透過正式 HTTP API 完成買家前置準備與下單（未以任何測試指令替代）：

1. **商品建檔、上架與入庫（後台正式 API）**：
   - `POST /api/v1/admin/catalog/categories` → HTTP `201`，建立分類 `cat_01a2d662422270009e3818cfb315efff`。
   - `POST /api/v1/admin/catalog/products` → HTTP `201`，建立商品 `prd_01a2d662428970008862cdbc5e2e247b`，含兩個 `ACTIVE` SKU：
     - SKU-1：`sku_01a2d662428a70009dee28240c496f1b`（`priceMinor=1500`，最小單位即 15 元、`TWD`）
     - SKU-2：`sku_01a2d662428a70019cc496864fe0181f`（`priceMinor=2500`，最小單位即 25 元、`TWD`）
   - `POST /api/v1/admin/catalog/products/prd_01a2d662428970008862cdbc5e2e247b/publish` → HTTP `200` 上架。
   - `POST /api/v1/admin/inventory/stocks/{skuId}/adjustments` → HTTP `200`，SKU-1 入庫 `+20`、SKU-2 入庫 `+15`。
2. **買家加入購物車（前台正式 API）**：
   - `POST /api/v1/cart/items` 加入 SKU-1 數量 `5`、SKU-2 數量 `3`；`GET /api/v1/cart` 確認結帳前購物車共 2 種 SKU、總數量 `8`、`totalAmountMinor=15000`（最小單位，即 150 元、`TWD`）。
3. **正式結帳下單**：
   - 呼叫 `POST /api/v1/checkouts`（`Idempotency-Key: qa-chk-idem-4bdae49-01`、`X-Correlation-Id: qa-chk-corr-4bdae49-01`，品項為 SKU-1 數量 `2`、SKU-2 數量 `3`，搭配合成測試收件人姓名／手機／地址）。
   - 回應 HTTP `201`：
     - `checkoutId`: `chk_bf5a596a-443e-422a-980a-e7a49fdb2d67`
     - `orderId`: `ord_01a2d662-4421-7000-953a-d990f5da18a5`
     - `orderNo`: `ORD-20270102-X2MKBV`
     - `totalAmountMinor`: `10500`（最小單位，即 105 元、`TWD`），`createdAt`: `2027-01-02T12:31:33.898878Z`，`paymentDeadlineAt`: `2027-01-02T12:46:33.898878Z`。

### 條件 2：購物車扣減跨事件追蹤（Tempo／Loki）

1. **Outbox 與 Inbox 紀錄**：
   - `mercato_outbox.outbox_events` 寫入 1 筆結帳事件：
     - `event_id`: `01a2d662-442a-7000-826e-8e276c8d6f7e`
     - `topic`: `mercato.order.events.v1`，`event_type`: `mercato.order.created`
     - `partition_key`: `chk_bf5a596a-443e-422a-980a-e7a49fdb2d67`，`aggregate_id`: `ord_01a2d662-4421-7000-953a-d990f5da18a5`
     - `status`: `PUBLISHED`（`retry_count=0`）
     - `correlation_id`: `qa-chk-corr-4bdae49-01`
     - `traceparent`: `00-6b35a7e364352380c818d77955182e04-62ca54cfe2cdb4e6-03`
   - `mercato_outbox.processed_events` 寫入：`consumer_group=cart`、`event_id=01a2d662-442a-7000-826e-8e276c8d6f7e`、`processed_at=2027-01-02 12:31:34.243638+00`。
2. **Tempo 跨事件 Trace 查詢（`GET /api/traces/6b35a7e364352380c818d77955182e04`）**：
   - 回傳共 `8` 個 span，原結帳 HTTP 請求與背景購物車消費者全數位於**同一條 Trace `6b35a7e364352380c818d77955182e04`**：
     - 根 HTTP span：`name=http post /api/v1/checkouts`，`kind=SPAN_KIND_SERVER`，`spanId=652939d1d8002ba8`，`status=201`，`outcome=SUCCESS`
     - 結帳受保護執行 span：`name=secured request`，`kind=SPAN_KIND_INTERNAL`，`spanId=62ca54cfe2cdb4e6`，`parentSpanId=652939d1d8002ba8`
     - 背景購物車消費者 span：`name=process mercato.order.events.v1`，`kind=SPAN_KIND_CONSUMER`，`scope=mercato-outbox-core`，`spanId=7a37d4e83293d6a3`，`parentSpanId=62ca54cfe2cdb4e6`（與 `outbox_events.traceparent` 的 parent span ID `62ca54cfe2cdb4e6` 完全吻合）
     - 其餘 5 個同 Trace 之 Spring Security filter／method 內部 span（`security filterchain before`、`authenticate bearertoken`、`authorize request`、`authorize method`、`security filterchain after`）皆無錯誤。
3. **購物車精準扣減結果（`GET /api/v1/cart`）**：
   - SKU-1 由 `5` 精準扣減 `2` → 剩餘 `3`（`subtotalMinor=4500`，最小單位即 45 元）。
   - SKU-2 由 `3` 精準扣減 `3` → 已自購物車移除。
   - 購物車總計收斂為 `distinctSkuCount=1`、`totalQuantity=3`、`totalAmountMinor=4500`（最小單位，即 45 元）。
4. **Loki 日誌查證（如實記錄；購物車失敗／重試日誌關聯本輪未實測）**：
   - 查詢 Loki `{service_name="mercato-core"}`（共 `11` 筆系統啟動與定期任務日誌，如 `StockReconciliationJob`、`AuditClientInfoPurgeJob`），查無 `OrderEventConsumer`、`OutboxRelay` 或 `CheckoutService` 針對本次正常結帳輸出的應用日誌；檢視程式碼確認此為現行設計（`OrderEventConsumer` 無 `Logger` 輸出；`CheckoutService` 與 `OutboxRelay` 僅於異常／重試路徑輸出 `WARN`／`ERROR` 日誌）。
   - 關聯欄位查證：`mercato_outbox.outbox_events` 存有 `correlation_id=qa-chk-corr-4bdae49-01` 與 `traceparent=00-6b35a7e364352380c818d77955182e04-62ca54cfe2cdb4e6-03`；`mercato_inventory.stock_movement` 僅存有 `correlation_id`（`inventory` V3 加入），`traceparent` 只存在 `mercato_outbox.outbox_events`。
   - **讀程式推論（未實測）**：`OrderEventConsumer.accept(...)` 於處理期間會將 `event.correlationId()` 注入 MDC，推論於異常或重試輸出日誌時可依同一 `trace_id` 與 `correlation_id` 關聯回原請求；此點僅屬讀程式推論，本輪並未製造購物車消費失敗情境實測，故列於下方未驗項目（備註：同一套 `OutboxRelay` 的失敗／重試路徑已於 `c7a76a3` 以搜尋消費者實機驗證過）。

### 條件 3：庫存同步預留與結帳觸發之庫存事件

1. **同步預留落於原結帳請求 Trace 內**：
   - `CheckoutService` 呼叫 `InventoryModuleApi.reserve` 為同步呼叫，執行於 `POST /api/v1/checkouts` 之 `secured request` span（`traceId=6b35a7e364352380c818d77955182e04`，`spanId=62ca54cfe2cdb4e6`；現行 OTel 設定未個別拆出 JDBC 子 span，同步預留與建單皆歸屬同一請求 Trace 與同一 `correlation_id=qa-chk-corr-4bdae49-01`）。
2. **DB 庫存預留與流水帳證據**：
   - `mercato_inventory.stock`：
     - `sku_01a2d662428a70009dee28240c496f1b`：`available_qty=18`、`reserved_qty=2`（由 `20/0` 轉移）
     - `sku_01a2d662428a70019cc496864fe0181f`：`available_qty=12`、`reserved_qty=3`（由 `15/0` 轉移）
   - `mercato_inventory.reservation`：`checkout_id=chk_bf5a596a-443e-422a-980a-e7a49fdb2d67`、`status=HELD`、`payment_deadline_at=2027-01-02 12:46:33.898878+00`。
   - `mercato_inventory.reservation_line`：2 筆明細（SKU-1 `2`、SKU-2 `3`）。
   - `mercato_inventory.stock_movement`：寫入 2 筆 `RESERVE` 流水（`available_before/after` 分別為 `20→18`、`15→12`，`reserved_before/after` 分別為 `0→2`、`0→3`，`checkout_id=chk_bf5a596a-443e-422a-980a-e7a49fdb2d67`，`correlation_id=qa-chk-corr-4bdae49-01`）。
   - 設計 §十一帳實核對 SQL：`0` 筆不符；背景 `StockReconciliationJob` 亦輸出 `Stock reconciliation found no mismatch`。
3. **結帳觸發之庫存背景事件**：
   - 實查 `mercato_outbox.outbox_events` 全部 4 筆事件（3 筆前置 Catalog 建檔／上架事件 + 1 筆 `mercato.order.created`），確認正常結帳成功流程**不會**額外寫出 `mercato.inventory.commands.v1` 事件。
4. **未驗，等對應功能（庫存背景指令）**：
   - 付款成功後確認扣減（`commit`）、寬限期重取（`reacquire`）、訂單取消回補（`cancelRestock`）、以及 15 分鐘逾時釋放（`release`）與正式 `CheckoutOrderLookup` 孤兒掃描，因對應付款／取消 HTTP 入口尚未上線，本輪均列為**未驗，等對應功能**，不以測試指令模擬。

### 條件 4：同 `Idempotency-Key` 重送冪等

- 以完全相同的 `Idempotency-Key: qa-chk-idem-4bdae49-01` 與相同請求內容（新 `X-Correlation-Id: qa-chk-corr-4bdae49-02-retry`）重送 `POST /api/v1/checkouts`：
  - 回應 HTTP `201`，回傳內容與首次下單完全一致（`checkoutId=chk_bf5a596a-443e-422a-980a-e7a49fdb2d67`、`orderId=ord_01a2d662-4421-7000-953a-d990f5da18a5`、`orderNo=ORD-20270102-X2MKBV`、`totalAmountMinor=10500`，最小單位即 105 元）。
  - `mercato_outbox.outbox_events` 中該 `checkout_id` 事件數維持 **`1` 筆**（無第二筆 `mercato.order.created`）。
  - `mercato_inventory.stock` 維持 SKU-1 `18/2`、SKU-2 `12/3`（無重複預留）。
  - `GET /api/v1/cart` 維持 SKU-1 數量 `3`、SKU-2 不存在（無重複扣減）。

### 條件 5：個資（PII）抽查

- 本次正式結帳使用合成測試收件人資料（合成中文姓名 10 字、合成 10 碼台灣手機號碼、合成中文地址 18 字），確認 `mercato_ordering.order_recipients` 已正常入庫（欄位長度 `10 / 10 / 18`）。
- 針對上述合成姓名（含子字串）、合成手機與合成地址（含路名子字串）共 5 組檢索關鍵字，實際全面掃描以下 4 處：

| 抽查來源 | 掃描範圍 | 命中筆數 | 判定 |
| --- | --- | --- | --- |
| **Loki 日誌** | `{service_name="mercato-core"}` 全時段全部回傳日誌（含 labels 與 line） | `0` | 通過 |
| **應用 stdout 日誌** | `mercato-app` 啟動至驗證完成完整 stdout／stderr 輸出 | `0` | 通過 |
| **Tempo Trace** | `/api/search?limit=100` 查詢上限 100 條，含結帳與重送這兩條（涵蓋兩者之所有 span、attributes、events；因剛好達上限 100 條，可能仍有其他背景追蹤未納入此抽查） | `0` | 通過 |
| **Outbox 事件負載** | `mercato_outbox.outbox_events.payload`（`mercato.order.created`） | `0` | 通過 |

---

## 三、未驗項目清單

| 項目 | 狀態 | 原因 |
| --- | --- | --- |
| **購物車背景處理失敗或重試時的日誌對回原請求** | **未驗** | 正常結帳成功流程中 `OrderEventConsumer` 不輸出日誌，失敗／重試日誌關聯僅為讀程式推論、本輪未製造故障實測（同一套 `OutboxRelay` 失敗路徑已於 `c7a76a3` 以搜尋消費者驗證過）。 |
| 付款成功後庫存確認扣減（`InventoryCommandConsumer` / `mercato.inventory.commit_reservation`） | **未驗，等對應功能** | 模組六 `payment` 尚未上線付款成功回呼正式 HTTP 入口。 |
| 寬限期內付款重取預留（`InventoryCommandConsumer` / `mercato.inventory.reacquire_reservation`） | **未驗，等對應功能** | 需待模組六 `payment` 與逾時併發仲裁端到端功能上線。 |
| 訂單取消庫存回補（`InventoryCommandConsumer` / `mercato.inventory.cancel_restock`） | **未驗，等對應功能** | 模組五 `ordering` 尚未上線買家／後台取消訂單 HTTP API。 |
| 15 分鐘逾時自動釋放（`mercato.inventory.release_reservation`）與 45 分鐘孤兒預留掃描（正式 `CheckoutOrderLookup`） | **未驗，等對應功能** | 待正式付款／逾時／孤兒掃描端到端整合驗收階段補驗。 |

---

## 四、資源清理確認

驗證結束後已停止自建 `mercato-app` 程序、刪除所有暫存腳本與設定檔，並執行 `docker compose -p qachktr ... down -v --remove-orphans` 徹底移除自建容器、網路與資料卷。核對結果：
- `docker ps -a --filter "name=qachktr"`、`docker volume ls --filter "name=qachktr"`、`docker network ls --filter "name=qachktr"` 皆為空。
- 連接埠 `28895` 無任何殘留監聽程序，且全程未動用 `8080`。
- 本機既有 `mercato-*` 容器（`mercato-postgres`、`mercato-redis`、`mercato-keycloak`、`mercato-otel-lgtm`、`mercato-local-mailpit-1`、`mercato-local-iam-prometheus-1`）狀態未受任何影響，且本 PR 僅包含純文件更新，未修改任何產品程式碼。
