# CAT-QA-23 告警、恢復與缺陷

[驗收基準與環境](README.md)｜[試跑門檻](../../catalog/operations-baseline.md)｜[CI](https://github.com/joe830507/mercato-platform/actions/runs/52943254487/job/163914623862)

2026-12-31 UTC。**失敗**。以下分開記錄資料來源。CI 的 test_catalog.py 驗規則，CatalogSyncIntegrationTest.searchRequestsHaveAHistogramAndNoMeterIsTaggedWithAnId 驗直方圖與低基數標籤，ProductIndexerFailureTest.databaseFailureIsRetried 與 invalidEventFailsAtOnceAndCanBeReplayedOnceCorrected 驗失敗分類。另以真實服務驗投遞與 Grafana 狀態。

## 事件與指標通過

1. 停用 Relay，在空庫建立 510 件種子與後續商品，10:06:02 起累積至 978 筆。另對 52 件雙 SKU 商品各降價 10000 → 1000 分並停用其中一個，10 件下架、10 件封存。10:08:23 成功審計累計改價 57、停售 57、下架 13、封存 12。
2. 在隔離庫將 seed0 v1 的 schema_version 設為 2，另用只失敗一次的索引 INSERT trigger 模擬 seed1 暫時錯誤。恢復 Relay。10:12:09.248 容器標準輸出 ERROR 記錄 FAILED，.392 WARN 排定重試。seed0 v1 FAILED（重試 0）、v2／3 PENDING，seed1 v1 重試 1 次後 PUBLISHED，seed1／2 均到 v2。10:12:24.357 修回 schema_version 1 後由 SUPER_ADMIN POST /api/v1/admin/outbox/01a2cb90-4ed5-7000-a3f9-fb72a8e5b91d/replay，傳入修正理由，受理 PENDING。10:13:08 前已確認 seed0 v3 為 3000 分，985 筆全 PUBLISHED，Inbox 985，沒有積壓。
3. 10:12:13–18 與 10:13:08–12 兩波各用庫存表排他鎖延遲 24 次查詢約 600 ms，短暫改名隔離庫存表得到 10 次 503，還原後連續 110 次成功。兩波落在 10:17:5x 評估點的相鄰五分鐘窗。Prometheus 10:15 查搜尋 HTTP 累計 200 × 478、400 × 20、503 × 20，300 ms 桶 469／518，失敗事件計數 1。該累計包含其他測試，分窗判斷以 Grafana 為準。停止 API 驗缺流後以一般參數重啟。

[Mailpit 告警時間](notifications.csv) 取自本機通知，對照 Grafana /api/prometheus/grafana/api/v1/rules。恢復指規則解除，未驗正式通知對象或人工結案等待期。未使用生產流量。

## 缺陷 A　事件追蹤中斷（高，CAT-NFR-005）

- 重現：為建立、上架、改名、改價、下架、再上架、封存依序送有效 W3C traceparent。依回應 correlationId 對照審計、Outbox 欄位與 JSON，另查上述失敗及重試的 Relay 日誌。
- 預期：可用 correlationId、traceparent 與商品 ID 追至事件及失敗、重試紀錄。
- 實際：7/7 的 outbox_events.traceparent 與 payload.traceparent 均 null。stdout 的 ERROR 與 WARN 有事件 ID、分區與 aggregate_id，缺原事件 correlationId、traceparent。排程 trace 不能代替原請求。
- [改價證據](http.csv)：商品 prd_01a2cb9625617000b2e106dcfc2d7c0d，v4，correlationId `29127716-4195-43ab-a948-48187c384e80`，事件 `01a2cb96-28cf-7000-b054-9180a7218856`。輸入 `00-a342866e68e4413db55bbb35ed9e4fcd-5edd21a1c0cd4a88-01`，審計 trace_id 與 Tempo trace `a342866e68e4413db55bbb35ed9e4fcd` 一致，Tempo 有 POST 改價 span。業務值與版本對帳正常。
- 限制：本版是單體內 Relay；Kafka 消費端接續追蹤未到階段。修正後另驗。

## 缺陷 B　Loki 未收到應用日誌（高，CAT-NFR-005，已知缺口）

- 重現：以 README 的 exec jar 啟動，設定 MERCATO_OTLP_LOGS_ENDPOINT 為隔離 LGTM 的 /v1/logs，製造上述不可重試及暫時失敗。查 Loki 的 service_name 值與 query_range，再由同一 OTLP HTTP 端點送一筆獨立 qa-canary 控制訊息。
- 預期：Loki 可查服務的 ERROR、重試與重送紀錄。
- 實際：10:14:56 標籤為空。10:15 控制訊息 HTTP 200，隨後僅 qa-canary 有結果，mercato-core 仍 0。該提交缺少應用日誌匯出 appender。stdout、Tempo、Prometheus 的成功紀錄均未計入 Loki。
- 限制：僅判定指定版本與上述啟動方式。未套其他分支或外掛代理。

## 最終狀態

10:18 停止專用 API，10:20:09 缺流 pending，10:21:55 收到 firing，10:22:04 重新啟動，10:23:02 Grafana 的 13 條規則全部 inactive、health=ok。恢復後查 seed0 得 3000 分，事件及 Inbox 仍各 1006。
