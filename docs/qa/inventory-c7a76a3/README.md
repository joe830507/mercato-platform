# 模組三：`INV-QA-19` 跨事件追蹤重驗紀錄（`c7a76a3`）

2027-01-02 UTC，QA 獨立重驗。基準 `c7a76a36f949ad03028d11f24018946d532c45bd`（`origin/main`，PR `#121`：`fix(outbox): 讓消費者接續事件的 W3C 遠端追蹤上下文（INV-QA-19）`）。前置整體驗收見 [705d790 驗收紀錄](../inventory-705d790/README.md)｜[驗收計畫](../../inventory/qa-test-plan.md)｜[需求追蹤矩陣](../../inventory/qa-rtm.md)

**結論：本輪針對 PR `#121` 補齊之跨事件 Trace 串聯，就當期可由正式入口觸發與可實測之範圍皆驗證通過、無缺陷，亦無 Flyway checksum 異常。**
- **已實機驗證通過**：正式 Catalog HTTP API 寫出 Outbox 事件至 Tempo 同一 Trace 出現 `CONSUMER` span（`process mercato.catalog.events.v1`）、單一事件觸發搜尋模組雙消費者（`CategoryIndexer`、`ProductIndexer`）各自產出獨立 `CONSUMER` span、正式 HTTP API 事件處理失敗（`STATUS_CODE_ERROR`）與後續重試落於同一條 Trace、以及隔離環境補充實測 `InventoryCommandConsumer` 於 Loki 寫出之日誌 `trace_id`／`traceId`／`span_id`／`correlation_id` 精準對回原 HTTP 請求與 Tempo `CONSUMER` span。
- **明確未測項目（待模組五 `ordering` 正式 HTTP API 交付後補驗，不以其他結果或單元測試替代）**：
  1. **庫存消費者（`InventoryCommandConsumer`）經由正式 HTTP API 觸發**：模組五（`ordering`）目前僅交付 OR3 內部狀態機與資料表（`4529937`），尚未上線正式結帳／取消／付款回呼 HTTP API，無正式 HTTP 入口會寫出 `mercato.inventory.commands.v1`。
  2. **購物車消費者（`OrderEventConsumer`）**：訂閱 `mercato.order.events.v1`（`mercato.order.created`），因模組五結帳建立訂單 HTTP API 尚未上線而無法由正式入口觸發，本輪標記為**未測**。

本紀錄已完全去敏，不含任何真實信箱、密碼、Token 或密鑰。

---

## 一、隔離測試環境與取樣設定

- **建置**：於基準 `c7a76a3` 執行 `mvnw.cmd -f mercato-core/pom.xml -pl app -am -DskipTests package` 產出 `mercato-app-0.1.0-SNAPSHOT-exec.jar`（JDK `25.0.4.1`）。
- **完全隔離 Docker Compose 堆疊（專案名 `qainvtr`）**：
  - 獨立容器：`qainvtr-postgres`（`postgres:18.7-alpine`）、`qainvtr-redis`（`redis:7-alpine`）、`qainvtr-keycloak`（`quay.io/keycloak/keycloak:26.8.4`）、`qainvtr-otel-lgtm`（`grafana/otel-lgtm:0.44.0`）。
  - 獨立網路 `qainvtr_default` 與獨立資料卷 `qainvtr_qainvtr-postgres-data`、`qainvtr_qainvtr-redis-data`、`qainvtr_qainvtr-keycloak-data`；所有連接埠僅綁定 `127.0.0.1` 且避開 `8080` 與既有 `mercato-*` 預設埠（應用 `28894`、PostgreSQL `25435`、Redis `26382`、Keycloak `28184`/`29004`、Grafana `23004`、Loki `23104`、Tempo `23204`、Prometheus `29094`、OTLP `24321`/`24322`）。
- **追蹤與取樣設定**：
  - `MANAGEMENT_TRACING_SAMPLING_PROBABILITY=1.0`（100% 全取樣匯出至 Tempo）。
  - `MERCATO_OTLP_TRACES_ENDPOINT=http://127.0.0.1:24322/v1/traces`、`MERCATO_OTLP_LOGS_ENDPOINT=http://127.0.0.1:24322/v1/logs`、`MERCATO_OTLP_METRICS_ENDPOINT=http://127.0.0.1:24322/v1/metrics`。
  - `MERCATO_AUTHORIZATION_SOURCE=token`，並於隔離 `qainvtr-keycloak` 取得本機開發管理員帳號之 JWT 呼叫後台 API。
- **Flyway 檢查**：啟動時所有模組 Flyway migration 正常套用完成（`Started MercatoApplication in 5.09 seconds`），無任何 checksum 不符或錯誤。

---

## 二、4 項必驗條件逐項實測證據（Tempo + Loki）

執行時間：2027-01-02 `07:57`–`07:58` UTC。

### 條件 1：API 觸發事件與 Tempo `CONSUMER` span

呼叫正式 Catalog 後台 HTTP API 建立分類與建立商品，並以原 HTTP 請求寫入 `mercato_outbox.outbox_events` 的 `traceparent` 拆出 `traceId` 實查 Tempo `/api/traces/{traceId}`：

1. **建立分類（`POST /api/v1/admin/catalog/categories`）**：
   - 請求與 Outbox 紀錄：HTTP `201`，`X-Correlation-Id: qa-trace-cat-8ba650c7`，`event_id=01a2d567-3a55-7000-8087-0b995adb2e33`，`topic=mercato.catalog.events.v1`，`event_type=mercato.category.changed`，`status=PUBLISHED`，`traceparent=00-0b1e3834a8e6b2173a95d2af51047161-cc765c8e8e38d64c-03`。
   - Tempo 查詢 `/api/traces/0b1e3834a8e6b2173a95d2af51047161`：回傳共 `9` 個 span，全部位於同一條 Trace `0b1e3834a8e6b2173a95d2af51047161`：
     - 原請求根 span：`name=http post /api/v1/admin/catalog/categories`，`kind=SPAN_KIND_SERVER`，`spanId=8698901a7be68203`
     - 原請求寫出 Outbox 時之內部 span：`name=secured request`，`kind=SPAN_KIND_INTERNAL`，`spanId=cc765c8e8e38d64c`，`parentSpanId=8698901a7be68203`
     - 背景消費者 span 1：`name=process mercato.catalog.events.v1`，`kind=SPAN_KIND_CONSUMER`，`scope=mercato-outbox-core`，`spanId=ebb573408da78886`，`parentSpanId=cc765c8e8e38d64c`
     - 背景消費者 span 2：`name=process mercato.catalog.events.v1`，`kind=SPAN_KIND_CONSUMER`，`scope=mercato-outbox-core`，`spanId=257b837f1a610131`，`parentSpanId=cc765c8e8e38d64c`
   - Inbox 紀錄：`mercato_outbox.processed_events` 寫入 `search.category-index | 01a2d567-3a55-7000-8087-0b995adb2e33`。

2. **建立商品（`POST /api/v1/admin/catalog/products`）**：
   - 請求與 Outbox 紀錄：HTTP `201`，`X-Correlation-Id: qa-trace-prod-603ccfb9`，`event_id=01a2d567-4d33-7000-a51d-26be11195602`，`topic=mercato.catalog.events.v1`，`event_type=mercato.product.changed`，`status=PUBLISHED`，`traceparent=00-05b8d777925dd34c6ef70f31c92c0a56-3d0e29e56dc00d39-03`。
   - Tempo 查詢 `/api/traces/05b8d777925dd34c6ef70f31c92c0a56`：回傳共 `9` 個 span，含 2 個 `SPAN_KIND_CONSUMER` span（`name=process mercato.catalog.events.v1`，`spanId=e500538b4b476a5e` 與 `5e96b13da499da08`，兩者 `parentSpanId` 皆為 `3d0e29e56dc00d39`）。
   - Inbox 紀錄：`mercato_outbox.processed_events` 寫入 `search.product-index | 01a2d567-4d33-7000-a51d-26be11195602`。

### 條件 2：三個消費者（搜尋／庫存／購物車）分別確認

| 模組與消費者 | 訂閱 Topic | 正式 HTTP 入口實測狀態 | 實測證據或未測原因 |
| --- | --- | --- | --- |
| **搜尋（search）**<br>`CategoryIndexer`、`ProductIndexer` | `mercato.catalog.events.v1` | **通過** | 兩個消費者皆訂閱同一 Topic；上述建立分類（`traceId=0b1e3834a8e6b2173a95d2af51047161`）與建立商品（`traceId=05b8d777925dd34c6ef70f31c92c0a56`）兩筆單一事件皆於 Tempo 同一 Trace 各自產生 **2 個獨立 `SPAN_KIND_CONSUMER` span**（`process mercato.catalog.events.v1`），並分別於 `processed_events` 寫入 `search.category-index` 與 `search.product-index`。 |
| **庫存（inventory）**<br>`InventoryCommandConsumer` | `mercato.inventory.commands.v1` | **正式 HTTP 入口未測**（另見下方補充驗證） | 模組五（`ordering`）目前僅交付 OR3 內部狀態機與資料表（`4529937`），尚未上線結帳／取消／付款回呼 HTTP API，無正式 HTTP 入口會寫出 `mercato.inventory.commands.v1`（既有 `POST /api/v1/admin/outbox/{eventId}/replay` 僅重送既已 `FAILED` 事件，不產生新指令）。待 `ordering` HTTP API 交付後補驗正式端到端。 |
| **購物車（cart）**<br>`OrderEventConsumer` | `mercato.order.events.v1` | **未測** | 處理 `mercato.order.created` 事件；因模組五（`ordering`）結帳建立訂單 HTTP API 尚未上線，目前無法由正式入口觸發 `mercato.order.created`。不以單元測試或非正式寫入替代實機證據，待 `ordering` 結帳 API 上線後補驗。 |

> **庫存消費者補充驗證（非正式 HTTP 入口，僅驗證消費者管線與條件 3 Loki 日誌）**：
> 在隔離庫 `qainvtr` 中，先以真實 HTTP 請求 `GET /api/v1/inventory/availability?skuIds=sku_qa_trace_check` 帶入 `X-Correlation-Id: qa-trace-inv-log-4d44abe9` 與 `traceparent: 00-be341615952d4dc0896f3c0c0a76b04e-682fddeb12374d74-01`（HTTP `200`），再以相同 `traceparent` 與 `correlation_id` 寫入一筆 `mercato.inventory.commit_reservation`（`event_id=c4a1eb6a-afea-4c7e-a510-3a7b40d0000a`，未知 `checkout_id=chk_qa_trace_b42beade`）至 `outbox_events` 由 `OutboxRelay` 投遞給 `InventoryCommandConsumer`。結果：`status=PUBLISHED`、`processed_events` 寫入 `inventory`，Tempo `/api/traces/be341615952d4dc0896f3c0c0a76b04e` 同時包含原 HTTP `SPAN_KIND_SERVER` span（`spanId=707ff40c664777f3`）與背景 `SPAN_KIND_CONSUMER` span（`name=process mercato.inventory.commands.v1`，`spanId=7aae8810dfe585c5`，`parentSpanId=682fddeb12374d74`）。此補充驗證**不**計為正式 `ordering` HTTP 入口端到端驗收。

### 條件 3：消費者寫出的 Loki 日誌（`traceId`／`trace_id` 與 `correlation_id` 關聯）

- **消費者日誌設計說明**：`search`（`CategoryIndexer`、`ProductIndexer`）與 `cart`（`OrderEventConsumer`）正常成功處理時本身無 `Logger` 輸出；三個模組中會於消費者處理過程主動輸出應用日誌者為 `InventoryCommandConsumer.reportRejection(...)`（`log.error("Inventory command rejected: ...")`）。
- **Loki 實查證據**（查詢 `{service_name="mercato-core"}`，對應上述 `InventoryCommandConsumer` 補充驗證）：
  - `logger_name`：`io.github.joe830507.mercato.inventory.internal.InventoryCommandConsumer`
  - `thread_name`：`scheduling-1`（背景 OutboxRelay 排程執行緒）
  - `severity_text`：`ERROR`
  - `line`：`Inventory command rejected: event_id=c4a1eb6a-afea-4c7e-a510-3a7b40d0000a, event_type=mercato.inventory.commit_reservation, checkout_id=chk_qa_trace_b42beade, outcome=NOT_FOUND, status=null`
  - Structured metadata 關聯欄位（與原 HTTP 請求及 Tempo `CONSUMER` span **完全一致**）：
    - `trace_id` / `traceId`：`be341615952d4dc0896f3c0c0a76b04e`
    - `span_id` / `spanId`：`7aae8810dfe585c5`（精準對應 Tempo `process mercato.inventory.commands.v1` 之 `CONSUMER` span）
    - `correlation_id`：`qa-trace-inv-log-4d44abe9`
- **備註（失敗重試之 Relay 日誌）**：條件 4 觸發重試時，`OutboxRelay` 於 `ConsumerTracing.consume` 結束、MDC 還原後寫出 `WARN` 日誌（`logger_name=io.github.joe830507.mercato.libs.outbox.OutboxRelay`），該筆日誌屬於 poller 上下文（其內文仍帶 `correlation_id=qa-trace-retry-e6832b97` 與原 `traceparent`），符合 `ConsumerTracing` 設計（消費者上下文於 `finally` 還原，不汙染 poller）。

### 條件 4：事件處理失敗後重試（同一條 Trace 且失敗 span 標示 `ERROR`）

透過正式 Catalog HTTP API 安全製造一次可重試的消費端資料庫取消錯誤：

1. **步驟**：
   - 於隔離庫獨立 DB 連線對已建立分類之 `mercato_search.category_index` 列執行 `BEGIN; SELECT category_id FROM mercato_search.category_index WHERE category_id = 'cat_01a2d5673a5370009562cd2b24e58ea7' FOR UPDATE;` 持鎖。
   - 呼叫正式 API `PUT /api/v1/admin/catalog/categories/cat_01a2d5673a5370009562cd2b24e58ea7`（`X-Correlation-Id: qa-trace-retry-e6832b97`）更名分類 → HTTP `200`，寫出 Outbox 事件 `event_id=01a2d567-63fc-7000-a39d-6f9c77e58ab7`，`traceparent=00-7c464c33d506413c7259d951bb773ef6-aa94cd3dd58b53ad-03`。
   - 偵測 `CategoryIndexer` 語句阻塞於該列鎖後，對該阻塞連線執行 `SELECT pg_cancel_backend(196)` 取消單次查詢；事件立即記錄 `QueryTimeoutException` 並進入待重試（`status=PENDING, retry_count=1`）。
   - 執行 `ROLLBACK` 釋放列鎖；`OutboxRelay` 自動重試後事件收斂為 `status=PUBLISHED, retry_count=1`。
2. **Tempo 實查結果**（`/api/traces/7c464c33d506413c7259d951bb773ef6`）：
   - 回傳共 `10` 個 span，原 HTTP `PUT` 請求、失敗嘗試與重試成功全數位於**同一條 Trace `7c464c33d506413c7259d951bb773ef6`**，其中包含 **3 個 `SPAN_KIND_CONSUMER` span**（`name=process mercato.catalog.events.v1`，`parentSpanId` 皆為 `aa94cd3dd58b53ad`）：
     1. 首次失敗嘗試：`spanId=f0f7fc300e149589`，`status={"code": "STATUS_CODE_ERROR"}`
     2. 重試成功（`CategoryIndexer`）：`spanId=aeab9cbc328ef5c2`，`status={}`
     3. 重試成功（`ProductIndexer`）：`spanId=56536a8c1e367716`，`status={}`

---

## 三、已知缺口與待補驗清單

1. **庫存消費者（`InventoryCommandConsumer`）正式端到端入口**：待模組五（`ordering`）交付結帳／取消／付款回呼 HTTP API 後，補驗由正式訂單 API 觸發 `mercato.inventory.commands.v1` 至 Tempo `CONSUMER` span 與 Loki 日誌之完整鏈路。
2. **購物車消費者（`OrderEventConsumer`）**：待模組五（`ordering`）交付建立訂單 HTTP API 後，補驗正式觸發 `mercato.order.created` 至 Tempo `process mercato.order.events.v1` `CONSUMER` span。
3. **跨事件 Trace 之 Loki 日誌涵蓋度**：目前 `search` 與 `cart` 消費者正常處理無日誌輸出，條件 3 係以隔離環境補充驗證 `InventoryCommandConsumer` 拒絕日誌實測；待 `ordering` 正式上線後一併複驗正式入口觸發之消費者 Loki 日誌。

---

## 四、資源清理確認

重驗結束後已停止自建 `mercato-app` 程序、刪除所有暫存腳本與設定檔，並執行 `docker compose -p qainvtr ... down -v --remove-orphans` 移除全部自建資源。核對結果：
- `docker ps -a --filter "name=qainvtr"`、`docker volume ls --filter "name=qainvtr"`、`docker network ls --filter "name=qainvtr"` 皆為空。
- 連接埠 `28894` 無殘留監聽行程，亦未占用 `8080`。
- 原有 `mercato-*` 容器（`mercato-postgres`、`mercato-redis`、`mercato-keycloak`、`mercato-otel-lgtm`、`mercato-local-mailpit-1`、`mercato-local-iam-prometheus-1`）狀態未受任何影響，且未修改任何產品程式碼。
