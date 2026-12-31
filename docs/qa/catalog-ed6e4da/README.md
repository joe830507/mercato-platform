# CAT-QA-23 事件追蹤與 Loki 匯出重驗

2026-12-31 UTC，QA Mary。基準 `ed6e4daacad253a246d569e1b5f3ae4627e629b9`（#81），並併入前輪 `47dd2fe4522aa89d158c3c56fc8100d04795d544`（#79）之四項事件追蹤重驗證據。[驗收計畫](../../catalog/qa-test-plan.md)｜[RTM](../../catalog/qa-rtm.md)｜[632170d 原驗收](../catalog-632170d/README.md)｜[632170d 告警與缺陷](../catalog-632170d/alerts.md)

**結論：CAT-QA-23 當期後端通過（事件追蹤四項＋Loki 匯出六項全數通過）。** Kafka 消費端接續追蹤未到階段（待 P2 Kafka 交付）；保留 `632170d` 原驗收歷史結果。公開紀錄已去敏，不含任何密碼、Token 或信箱原值。

---

## 一、Loki 應用程式日誌匯出六項重驗（`ed6e4da`／#81）

執行時間：2026-12-31 12:31–12:34 UTC。

### 環境與方法

- **建置**：於 `ed6e4daacad253a246d569e1b5f3ae4627e629b9` 以 JDK 25、Maven wrapper 離線執行 `-pl app -am -DskipTests package`，取得 `mercato-app-0.1.0-SNAPSHOT-exec.jar`。
- **隔離堆疊**：依 [mercato-infra/local/README.md](../../../mercato-infra/local/README.md) 建立獨立專案 `qal81`（獨立容器名 `qal81-*`、獨立庫與帳號 `qal81`、獨立卷與網路），含 PostgreSQL 18.7（正式 Flyway）、Redis 7、Keycloak 26.8.4（測試 realm 副本）與 Grafana LGTM 0.44.0。主機僅綁定 `127.0.0.1`（API `28889`、PG `25432`、Redis `26379`、Keycloak `28181`/`29001`、Grafana `23001`、Loki `23101`、Tempo `23201`、OTLP `24317`/`24318`），未占用 `8080`，未觸碰既有 `mercato-*` 容器與資料。
- **啟動參數**：`MERCATO_AUTHORIZATION_SOURCE=database`、`MANAGEMENT_TRACING_SAMPLING_PROBABILITY=1.0`，搭配合成 `SUPER_ADMIN` 帳號驗證真實簽章與資料庫授權。
- **清理**：驗收完成後停止自建應用並執行 `docker compose down -v --remove-orphans`，刪除 4 個自建容器、3 個卷與網路；按名稱查詢 `qal81` 容器、卷、網路皆空，`28889` 埠已釋放。未修改產品程式碼。

### 六項驗證證據

| 項次 | 驗收項目 | 判定 | 實測證據（UTC） |
|---|---|---|---|
| 1 | Loki `service_name="mercato-core"` 可查 INFO、WARN、ERROR | 通過 | `/loki/api/v1/label/service_name/values` 回傳 `["mercato-core"]`。依 `{service_name="mercato-core"} \| severity_text="..."` 實查：`INFO` 10 筆（例 `AdminOutboxReplayService` `Admin outbox replay succeeded`）、`WARN` 8 筆（例 `OutboxRelay` `scheduled retry`）、`ERROR` 1 筆（`OutboxRelay` `transitioned immediately to FAILED`）。 |
| 2 | Relay retry 與 FAILED 於 Loki 以 `correlation_id` 對應同一 Outbox 事件 | 通過 | 對商品 `prd_01a2cc162288700095db87681542f5b1` 注入兩組隔離庫故障：<br>① **Retry**：改價 4000 分觸發一次性搜尋索引寫入失敗。Outbox 事件 `01a2cc16-2b07-7000-a3a3-0fc4e0cf9e45`（`correlation_id=e69c70c8-2b41-43ab-8e70-18803506df0a`、`traceparent=00-05818773594e07e3e77fa0a96f4597b3-9e816b703c598b18-03`）最終 `PUBLISHED`、`retry_count=1`。Loki 查 `correlation_id` 命中 1 筆 `OutboxRelay` `WARN`（同 `event_id`、`retry_count=1`）。<br>② **FAILED**：改價 5000 分將 Outbox `schema_version` 置 2。事件 `01a2cc16-3804-7000-8ce9-95bb7377be5e`（`correlation_id=510d5ea7-1029-4564-ae5e-5f29534774fb`、`traceparent=00-e034e93ce8a2f6680ae54a84dd2c5793-999c26ca7387cf01-03`）立即 `FAILED`、`retry_count=0`。Loki 查 `correlation_id` 命中 1 筆 `OutboxRelay` `ERROR`（同 `event_id`、`non_retryable=true`、`exception_type=NonRetryableEventException`）。修回 `schema_version=1` 後以授權 API `POST /api/v1/admin/outbox/01a2cc16-3804-7000-8ce9-95bb7377be5e/replay`（`correlation_id=011e87ee-145c-4d01-98a0-8383d14feca9`）重送成功。 |
| 3 | 日誌 `trace_id` 實查 Tempo 對應 trace | 通過 | 取 Loki 日誌 structured metadata 之 3 筆 `trace_id` 逐一 GET Tempo `/api/traces/{traceId}`，3/3 回傳 HTTP 200：<br>① HTTP 重送日誌 `AdminOutboxReplayService`（`INFO`、`correlation_id=011e87ee-145c-4d01-98a0-8383d14feca9`）`trace_id=c3b15f4c206ba3ea8a6c483593efc37d` → Tempo 回 7 個 span（含 `http post /api/v1/admin/outbox/{eventId}/replay`、`secured request`、`authenticate bearertoken`、`authorize method`、`authorize request`）。<br>② Relay `WARN` `trace_id=2bb9dd3634a05b7bc663a72948c7feca` → Tempo 回 1 個 span（`task outboxRelayScheduler.poll`）。<br>③ Relay `ERROR` `trace_id=40be4cd7420b37ede034791475213ee1` → Tempo 回 1 個 span（`task outboxRelayScheduler.poll`）。 |
| 4 | 索引標籤無商品、SKU、帳號、事件 ID | 通過 | 實查 Loki `/loki/api/v1/labels` 僅回傳 `["service_instance_id", "service_name"]`；`/loki/api/v1/series?match[]={service_name="mercato-core"}` 僅 1 條 series（`service_name="mercato-core"`、`service_instance_id="362adb16-d6ae-4ba9-ad04-ad5297661bde"`）。其餘欄位皆為 structured metadata，索引標籤無商品 ID、SKU、帳號 ID 或事件 ID。 |
| 5 | 合成 Token、密碼、信箱（含句尾緊接句點）送達且原值零命中 | 通過 | 以隔離庫一次性觸發異常，分別送出三組獨立探針（避免 `Authorization:` 遮蔽整行影響獨立驗證）與一組綜合探針，確認皆送達 Loki 且已完成遮蔽：<br>① Token 探針 `qa81-sep-tok`（1 筆）：`qa81-sep-tok Bearer [REDACTED] and jwt [REDACTED] done`<br>② 密碼探針 `qa81-sep-pwd`（1 筆）：`qa81-sep-pwd password=[REDACTED] done`<br>③ 信箱探針 `qa81-sep-eml`（1 筆）：`qa81-sep-eml notify [REDACTED_EMAIL] now. Contact [REDACTED_EMAIL].`（句尾句點 `.` 保留，緊接句點前之信箱已遮蔽）<br>④ 綜合探針 `qa81-redact-probe`（1 筆）：`Authorization: [REDACTED]`<br>以全部合成原值（Bearer Token、JWT、密碼、句中信箱、句尾句點前信箱）於 Loki 全串流 `{service_name=~".+"} \|= "<原值>"` 搜尋，**全數 0 命中**。 |
| 6 | 停自建 LGTM 後 API 正常、stdout 繼續 | 通過 | 12:34:15Z 停止 `qal81-otel-lgtm` 後實測：`GET /actuator/health` 回 200（15 ms）、授權寫入 `POST .../skus/{skuId}/price` 回 200（32 ms，前次 12:32:23Z 停機實測亦 200／47 ms）、未授權與防火牆請求於 0–32 ms 正常回 401／400，未遭 OTLP 匯出器阻塞。應用 stdout 持續寫入（由 149,178 bytes 增至 158,048 bytes），含停機後 12:34:22Z 新增之 `MercatoAuthenticationEntryPoint` 與 `MercatoRequestRejectedHandler` WARN 日誌。 |

*註：HTTP 請求執行緒（如 `AdminOutboxReplayService`）之 `correlation_id` 同時寫入 Loki structured metadata 與本文，可用 `\| correlation_id="..."` 查詢；排程執行緒（`OutboxRelay`）之 `correlation_id` 位於本文鍵值 `correlation_id=...`，可用 `\|= "<id>"` 或 `\| logfmt \| correlation_id="<id>"` 對應同一 Outbox 事件。*

---

## 二、前輪事件追蹤四項重驗證據（`47dd2fe`／#79）

以下併入前輪獨立重驗紀錄（`CAT-QA-23-trace-47dd2fe.md`），執行時間 2026-12-31 11:20–11:24 UTC，基準 `47dd2fe4522aa89d158c3c56fc8100d04795d544`（#79）。

### 環境與方法

從指定 Git 物件匯出獨立副本，JDK 25、Maven wrapper 離線 `-pl app -am -DskipTests package` 成功。以 exec jar 啟動，PostgreSQL 18.7 正式 Flyway、Redis 7、Keycloak 26.8.4 測試 realm、`database` 授權與合成 `SUPER_ADMIN`，LGTM 0.44.0 僅查 Tempo，採樣率設 1。專案及 DB 為 `qat47`，主機 loopback `28888`／`28180`／`23200`，未占 `8080`。結束後刪除專用五容器、三卷與網路，按名稱檢查皆空。

### ① HTTP 寫入與追蹤通過

商品 `prd_01a2cbd5f7b070008482b0f3ba74fbf3`，新增 SKU `sku_01a2cbd5f81f7000a0a6d3dcbeac4cd1`。5 筆商品、5 筆 SKU 異動各有一筆事件。奇數版不送上游 `traceparent`，偶數版送不同的有效上游值。10/10 欄位非空，符合 W3C Trace Context 00 版格式（32／16／2 位小寫十六進位，trace-id、parent-id 均非全零）。10/10 `payload.traceparent`、`eventId`、`correlationId` 與欄位逐字一致，`correlationId` 同 HTTP 回應。

逐筆 GET Tempo `/api/traces/{traceId}`，解碼回傳 ID 並核對方法與路由。10/10 皆為不同請求，事件 trace ID 等於對應 HTTP server trace ID；事件所載 span 為 `secured request`，10/10 直接父節點為表列 HTTP server span；5/5 有上游者確認 HTTP span 父 ID 等於上游 parent-id。下表路徑相對於 `/api/v1/admin/catalog/products`，時間為 HTTP 回應（UTC）。

| 版 | UTC | 動作 | HTTP | correlationId | eventId | Outbox 與 payload 的共同 traceparent | Tempo HTTP span ID |
|---|---|---|---|---|---|---|---|
| 1 | 11:22:07.197 | POST / | 201 | 20f8810b-2761-4ef9-b1cc-f5a47799f3d3 | 01a2cbd5-f7c5-7000-9390-d17bd97e4b7d | 00-19bc0c3545032bebe6e686b22e2b3016-c1bdd3ef655b2866-03 | 11e4af03e7bd42e1 |
| 2 | 11:22:07.251 | PUT {productId} | 200 | e8db546f-1984-4374-90c0-231c81ad5365 | 01a2cbd5-f808-7000-9c03-545c807ae610 | 00-7f05035c69184373a8d315ce3132df7e-2dc88b82f49060c7-01 | e66c252258cee4d9 |
| 3 | 11:22:07.280 | POST {productId}/skus | 201 | b725c509-edd2-4099-8cc6-6c955ecaed6f | 01a2cbd5-f827-7000-acdb-284a53790e83 | 00-1d114433cf897518d41a7ef3591fc923-41c9cafe58f21f69-03 | 3d578e71a7b3985e |
| 4 | 11:22:07.313 | PUT {productId}/skus/{skuId} | 200 | 06101ae9-e049-4c42-9591-ae0f8f7f7c38 | 01a2cbd5-f848-7000-b9b6-9920d5b3e862 | 00-391120dc4147405387e1e8a9348e9d9b-1ac2b6d7554aab8d-01 | b45a406b79cdf873 |
| 5 | 11:22:07.364 | POST {productId}/publish | 200 | ed43d517-a83c-4fea-bbb3-c4f27a58ecfb | 01a2cbd5-f87a-7000-97ab-dd8fb3ab8be1 | 00-714d119d608cc841c617f882dc7c9582-7b20c1aef64e6cde-03 | a0188828de3bcf69 |
| 6 | 11:22:07.404 | POST {productId}/skus/{skuId}/price | 200 | bd363dc8-7f3d-425f-ae3c-e463416471aa | 01a2cbd5-f8a0-7000-9fdd-f8dca9b7ff53 | 00-30350994b0654561aee8d2dee6d9a0cb-1762e5cb4e1f31b1-01 | 902f95dd7d9d66fc |
| 7 | 11:22:07.437 | POST {productId}/skus/{skuId}/deactivate | 200 | b635a9a9-092e-4928-b1ad-757e49e49f4f | 01a2cbd5-f8c2-7000-b32b-92c01a7a222d | 00-a8592eb074c5bdc0289e6aa936e11b60-f84a0c63d1577c2f-03 | 73fa7775ff984881 |
| 8 | 11:22:07.461 | POST {productId}/skus/{skuId}/activate | 200 | bd077433-f6bf-4aa3-b97d-109729960e36 | 01a2cbd5-f8de-7000-8b8a-72e257cbcc19 | 00-b44d037d6ab148b3918ba1f5ed314597-ef13f143f3251a42-01 | cf367fec1f523578 |
| 9 | 11:22:07.508 | POST {productId}/unpublish | 200 | e2c688e9-8ae2-4af4-9470-b904b6767d74 | 01a2cbd5-f90c-7000-b90c-c1bb694c8bdf | 00-20342bdf2908db44f9fbd4731adf3dc1-44ec408b3ac4063d-03 | 1c6b1ddaad905b0f |
| 10 | 11:22:07.543 | POST {productId}/archive | 200 | cc7c1a2f-a0ce-43b5-bf4e-c9fb20f880ef | 01a2cbd5-f92d-7000-815e-a12fe2132766 | 00-c1955f0ae5bb4f9d9665ca461db5df51-231370e1323669bc-01 | 0cb9eec20e104189 |

### ② 無請求脈絡通過

11:21:18.731 啟動重建為 0 件，11:21:19.215 `SampleDataLoader` 載入 11 分類及 15 商品。11 筆分類、30 筆商品事件的欄位及 payload 取值均空，41/41 `PUBLISHED`，按 `event_id` 查 `processed_events` 全部存在，分類及商品索引分別 11 與 15 列（例：事件 `01a2cbd5-3c6e-7000-ba13-9960dbee84d5` v2）。再次啟動略過種子，11:21:42.929 記錄 `rebuilt products=15`，事件仍 41 筆；重建直接改讀模型未產生新事件，送達證據來自無 HTTP 的啟動種子。

### ③ Relay stdout 通過

僅在隔離庫加故障 trigger，用 `event_id` 對應表中原事件，逐字比對 stdout 的 `correlation_id` 與 `traceparent` 均相符（排程自身 trace 不作事件比對）：
- v6 改價至 4000 分，索引 INSERT 首次失敗：11:22:07.638 `WARN` `scheduled retry`，`retry_count=1`，之後 `PUBLISHED` 且 Inbox 有紀錄。
- v7 停售將 Outbox `schema_version` 置 2：11:22:08.655 `ERROR` `immediately to FAILED`，`retry_count=0`，Inbox 無該事件，v8～10 均 `PENDING`。

### ④ 重送通過

僅修回 v7 `schema_version=1`，11:22:48.100 由授權 API `POST /api/v1/admin/outbox/{eventId}/replay` 帶理由，回 200 `PENDING`，4 秒後 `PUBLISHED`。FAILED、修正後、重送完成後的 `traceparent` 及 payload 值均為 `00-a8592eb074c5bdc0289e6aa936e11b60-f84a0c63d1577c2f-03`，`eventId`、`correlationId` 維持原值。v8～10 解除阻塞，索引 v10 不可見，最終 52 筆 `PUBLISHED`、52 筆 `processed_events`（41 啟動、1 測試分類、10 商品相關）。

---

## 三、已接受限制與未到階段

### 已接受限制（#81 範圍）

1. **啟動早期與關閉後僅 stdout**：應用程式上下文尚未建立 OpenTelemetry SDK 前與關閉後的日誌僅寫入 stdout，不匯出至 Loki。
2. **長停機佇列溢出不補送**：OTLP 匯出佇列採有界記憶體佇列（預設上限 2048），LGTM 長時間不可達導致佇列滿時新紀錄會被丟棄且不補送；stdout 仍完整保留。
3. **規則遮蔽邊界**：遮蔽依賴名稱、scheme 與格式比對，無法辨識無敏感名稱或無固定形狀的密鑰；應用程式碼仍不得記錄密鑰。

### 未到階段

- **Kafka 消費端接續追蹤**：本版為單體內 Relay，跨 Broker 消費端接續追蹤待 P2 Kafka 交付後另驗。
