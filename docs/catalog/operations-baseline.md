# Catalog & Search 維運與告警基線

適用於 P0a 單體內的 PostgreSQL 搜尋讀模型。值班時先判斷影響範圍：搜尋正常應在商品異動後 5 秒內收斂；商品詳情 API 和結帳直接讀取 `catalog`，改價與下架在提交後立即生效。搜尋仍有舊價但結帳回源正確，應查索引同步；結帳也出現舊價，應立即交由商品與結帳負責人處理。[需求 CAT-FR-008、CAT-NFR-005](prd-srs.md)

| 狀態 | 值班可使用或部署前需補齊的能力 |
| --- | --- |
| 已合併實作 | 商品交易寫入 Outbox，Relay 在單體內投遞 `mercato.product.changed`。Inbox 去重、商品版本比對、分類異動事件與墓碑、catalog／search V3、分類優先的分批重建、依 topic 的失敗計數、失敗清單與授權重送、積壓與索引延遲指標、搜尋耗時直方圖，後台分類與商品 API（建立、修改、上架、下架、封存）及其審計，後台 SKU 新增、修改、改價、啟用與停售（停用）API、改價次數與降幅分布，以及上下架與停售計數 `mercato_catalog_status_changes_total{action}`（含 `sku_deactivate`）。 |
| 尚未實作 | P1 前台事件清除與 P0b OpenSearch。 |
| 已同意試跑 | 2026-12-31，owner 同意同步、搜尋、大量改價或下架三組採用下列試跑門檻。依壓力測試與平日、促銷及批次作業的實際流量校準後才定案。正式通知對象與促銷例外仍待上線前確認。 |

實作入口見 [SearchService](../../mercato-core/modules/search/src/main/java/io/github/joe830507/mercato/search/internal/SearchService.java) 與 [OutboxRelay](../../mercato-core/libs/outbox-core/src/main/java/io/github/joe830507/mercato/libs/outbox/OutboxRelay.java)。新增能力與交接順序見[模組設計第 5、7、8、9、12 節](../design/catalog-search.md)。

## 部署檢核

1. **先確認升級條件。** `catalog` V3 遇到任一分類、商品或 SKU 即以 `mercato_catalog is not empty` 中止，三表皆空直接升級。只有人工確認可拋棄且已備份的本機開發庫才考慮整庫重設；這會清除 PostgreSQL 中的帳號、角色、審計、商品、庫存、Outbox、Inbox、搜尋索引及其他模組資料。共用庫或需保留資料請停止，另訂遷移方案。詳見[本機前提與直接啟動 jar](../../mercato-infra/local/README.md#catalog-v3-and-existing-development-databases)。
2. **檢查 migration 與權限。** 依設計先備妥 IAM 權限點、角色與審計白名單，再驗 Flyway 歷史。`catalog` V3 須在 `category`、`product`、`sku` 三表皆空才繼續；任一非空即中止並回滾，保留資料供核對。整庫重設是獨立的開發環境作業，migration 不自動刪資料。確認 `catalog` V3 完成後，`search` V3 才清空派生的 `product_index`、增加欄位並建立 `category_index`。[資料庫設計與遷移順序](db-schema.md)
3. **驗證重建資料。** 需範例資料時，使用更新過的種子與 `MERCATO_SAMPLE_DATA_ENABLED=true`；依設計僅在分類為空時經模組 API 以單一交易載入分類與商品。核對分類樹、商品／SKU 數與關聯、品牌、貨號、規格、主圖、分為單位的價格及可售狀態；確認庫存種子與 SKU 對應、權限及依賴模組測試資料均已恢復。數量差異或半套資料要先找出來源。
4. **升級讀取端再開放寫入。** 所有事件讀取端均須支援舊快照的預設值、新欄位、512 字的 `specName` 與 `ARCHIVED`。確認舊實例全數停止才開放封存；舊消費者可能把分類事件略過並視為已完成，部署後必須重建一次索引。依下節校驗後才將搜尋標為就緒，後台寫入亦須通過 IAM 部署檢核。
5. **驗詳情頁 HTML 與回源。** HTML 最長快取 **60 秒**，含 CDN 與 ISR／SWR 提供舊內容的總時間。瀏覽器載入後重讀 `GET /api/v1/products/{productId}`，驗證回應為 `no-store`、下架回 `404`，庫存另取即時資料。P1 由商品事件透過 Relay 觸發 Nuxt On-Demand ISR／CDN Purge Webhook，按商品提前清除。部署驗收先暖快取、記錄時間與舊價，再以測試商品改價或下架：查詳情 API、結帳檢核與瀏覽器重讀結果立即反映異動；查同一商品快取的 HTML 在事件送達後提前更新。在隔離驗收環境模擬清除延遲或失敗，從原頁快取起算滿 60 秒後仍須取得新內容；若仍見舊頁，停止放行並查快取標頭、CDN 規則與重新產頁結果。[UI 規格 Q-11](ui-spec.md)｜[平台前台渲染與失效設計](../mercato.md)

## 同步與搜尋告警

P0a 觀察 `mercato.catalog.events.v1` 的 Relay 與 PostgreSQL 寫入；商品以商品 ID、分類事件以分類 ID 分區。用 Grafana 對齊指標（Prometheus／Mimir）、Loki 錯誤日誌與 Tempo trace。個案以 `eventId`、分區鍵、`correlationId`、`traceparent` 查日誌與審計；避免將商品、SKU 或操作者 ID 當指標標籤。

[本機規則](../../mercato-infra/local/grafana/catalog.yaml)每分鐘評估，寄到 Mailpit 的 `catalog@example.invalid`，尚未接正式通知。表內通知對象僅供討論，解除條件供人工結案；Grafana 條件消失或一般規則無資料會自行恢復。從 repo 根目錄執行 `python -B mercato-infra/local/grafana/test_catalog.py`（需 Docker）；修改同目錄 `catalog_rules.py` 後以 Python 執行該檔重新產生 YAML。

- OTLP 每 15 秒送累計值，Prometheus 選 `job="mercato-core"`、非空 `instance`。依 JVM 取窗末值減窗首前一分鐘內最後一筆，再跨實例加總；變小視為重置，採末值。新 JVM 以 `process_start_time_seconds` 判斷，首筆從零算。缺基準的舊實例取窗內最小值作基準；HTTP 狀態序列按需產生，窗首有 JVM 心跳時視首次出現為新序列。缺流、短命實例與匯出間隔可能造成計數誤差，請用審計與日誌核實。
- `catalog-missing` 檢查最近 1 分鐘。全體無啟動時間，或仍有心跳的任一實例缺少下列常駐訊號、最新值為 NaN、無限或負數時進入等待。檢查範圍含兩個積壓 gauge、失敗計數、索引 5 秒桶、改價雙向、降幅總數與兩個相減桶、四種狀態。沒有搜尋流量時可無 HTTP 序列；單一 JVM 完全消失須另核部署副本數。
- `catalog-missing` 首次評估異常時進入 pending，之後每分鐘評估一次，持續異常滿 2 分鐘才轉為 firing。等待期間若評估恢復正常即取消計時，短暫啟動缺流不通知。最新 NaN 不必等舊樣本退出缺流窗，從 Prometheus 收到 NaN 到 firing 通常約 2–3 分鐘；從資料庫斷線起算還要加上採樣過期及 OTLP 匯出時間。若完全停止送樣，最後一筆需先退出 1 分鐘查詢窗，從最後樣本到 firing 通常約 3–4 分鐘。實際收信另受通知分組等待（新群組 5 秒）與傳送延遲影響。
- 本機隔離演練中，停止測試 PostgreSQL 後最後成功採樣超過 15 秒，JVM 兩個 gauge 回傳 NaN，Prometheus 查詢仍有序列且值為字串 `"NaN"`。Grafana 從正常轉為 firing；重啟該庫後核對新採樣、兩個值與告警恢復。值班先查 `Sampling the outbox backlog failed`、連線池及 OTLP，再查積壓，切勿把 NaN 當作零。

| 訊號與量測方式 | 試跑觸發條件 | 建議解除條件 |
| --- | --- | --- |
| 已有 `mercato_outbox_failed_total{topic}`。以失敗清單與消費者 ERROR 核實事件及分區 | 5 分鐘內新增 ≥ 1 筆即通知值班；查到 catalog 分區被擋即開同步事故 | 確認受影響事件已投遞、同鍵後續事件已前進，且 10 分鐘無新增失敗 |
| 已有 `mercato_outbox_pending_events{topic}`、`mercato_outbox_oldest_pending_seconds{topic}`。每 5 秒按 topic 統計所有待處理事件（含退避中、被 `FAILED` 擋住的），快取採樣值；年齡自事件寫入 Outbox 起算，空佇列為 0；距最後成功採樣超過三個週期即為 NaN。每個實例回報同一份全表數字，跨實例取 `max`，不可加總 | 筆數 ≥ 100 持續 5 分鐘或最舊年齡 > 5 秒持續 2 分鐘先警示；年齡 > 30 秒持續 5 分鐘升級值班 | 筆數 < 100 且最舊年齡 ≤ 5 秒持續 10 分鐘，確認實際仍有成功投遞或佇列已清空 |
| 已有 `mercato_search_index_delay_seconds`（直方圖，以 `_bucket` 增量按 `le` 加總計算 p95），自事件 `occurredAt` 量至索引寫入提交；重建、重複與過期事件不計，重送的舊事件會是很大的值 | 有樣本時，5 分鐘 p95 > 5 秒即警示；積壓上升且無新寫入樣本時按積壓告警處理 | 新事件寫入成功且 p95 ≤ 5 秒持續 10 分鐘；低流量時抽核最近事件的時間與版本 |
| 搜尋路徑 `/api/v1/search/products` 的 HTTP 請求計數、5xx 比率（`http_server_requests_seconds_count` 的 `status=~"5.."` 增量占比）及耗時；直方圖 `http_server_requests_seconds_bucket` 只有這個路徑開啟，含 300 ms 邊界 | 每 5 分鐘至少 100 次請求時，5xx ≥ 1% 或 p95 ≥ 300 ms 連續兩窗警示；P0b 百萬 SKU 的驗收目標為 p95 < 300 ms | 同等流量連續兩窗低於觸發值，抽查受影響查詢可用 |

**值班處置**

1. 先看失敗增量與待處理年齡。該 topic 失敗增量須比對失敗清單；`FAILED` 本身不算待送，同分區後續 `PENDING` 仍算待送，最舊年齡會繼續升高。只看待處理筆數會漏掉已轉 `FAILED` 且沒有後續事件的商品。從事件型別、版本、首個錯誤與同鍵序列判斷是單鍵阻塞，或多鍵同時出現退避。監控缺資料時先查採集與 Relay 排程。
2. 格式、`schemaVersion`、必要欄位、商品 ID／版本不符會觸發 `NonRetryableEventException`，直接轉 `FAILED`。暫時性資料庫寫入失敗走退避重試；查 Relay、連線池、交易鎖及部署時間。同鍵後續事件等待，其他鍵可繼續；保留原事件與錯誤，不跳過分區頭。
3. 修復相容性或寫入依賴後，由有權限者查 `GET /api/v1/admin/outbox/events?status=FAILED`，由 ADMIN 經 `POST /api/v1/admin/outbox/{eventId}/replay` 重送原事件並記錄原因。驗收須追到再次投遞、索引版本及同鍵隊列前進；重送受理本身不足以結案。仍失敗時停止重送，交由事件產生端與消費端共同處理。[重送與權限實作](../../mercato-core/modules/iam/src/main/java/io/github/joe830507/mercato/iam/internal/web/AdminOutboxReplayController.java)

## 索引重建 Runbook

1. **決定時機。** V3 部署、舊實例可能略過分類事件、`SearchText` 或索引欄位變更、版本對帳有差異時重建。先記錄應用版本、catalog 基準數量、搜尋錯誤率、待處理年齡及代表商品／分類版本。確認 catalog 公開介面可讀、資料庫容量與連線足夠，釐清既有 `FAILED` 分區；重建只修讀模型，不會解除失敗事件。
2. **啟動一次。** 使用既有內部 `SearchModuleApi.rebuildIndex()`，或單一實例以 `MERCATO_SEARCH_REBUILD_ON_STARTUP=true` 啟動一次，下次啟動恢復原設定。無對外重建 API。保留查詢與正常事件消費；例行重建期間每批資料原子替換，V3 剛清空索引時則只能查到已建部分。
3. **先分類。** 在一筆交易取得重建鎖，先鎖 `category_index` 現有列，再讀 `catalog.listCategories()`。快照版本相同或較新才覆寫；原先鎖住但來源已無的列標記 `deleted`、保留版本。並行新增的分類不在這批鎖定列，不誤標刪除。後續分類事件只套用更高版本，刪除墓碑阻止遲到的更名讓分類復活。
4. **再商品。** 經 catalog 公開 API 依 ID 分批（預設 500 筆），每批一筆交易，取重建鎖後刪除該範圍的舊索引，再回源讀取並寫入。並行事件等待該批完成或依版本決定是否覆寫；Inbox 去重與較大版本條件共同防止舊快照覆蓋新值。草稿、下架及封存商品保留不可見列。禁止跨 schema JOIN 或清空在線索引來替代分批重建。
5. **校驗與放行。** 核對完成日誌、處理筆數，待事件追平後以 catalog API 與 search 各自的資料比對 ID、版本、可見／不可見數；有同時寫入時重讀變動的 ID 後再判定差異。抽驗上架商品的可售 SKU 與價格區間、下架／封存不出現在搜尋、全缺貨仍可搜尋。V3 再驗分類路徑、分類更名可用新名稱搜尋、墓碑不被舊事件覆蓋；商品事件先到時路徑可篩選，名稱要等分類事件。在重建期間改價或下架一個測試商品，確認最終版本與 catalog 一致，同時記錄搜尋可用性、積壓及失敗清單。
6. **中斷與回滾。** 批次失敗時由交易回滾當批，先前已提交的批次保留。記錄失敗批次與錯誤，修正後從頭重跑並重做校驗。校驗失敗即停止放行並保留回源詳情與結帳；已提交的整次重建無法以一次交易整體回滾。需退版時先停止新功能寫入，驗證候選版本可讀目前 schema、既有新欄位及已發出的封存／分類事件，再用相容版本重建。無相容版本時維持限制並向前修復；避免重新啟用會略過分類或阻塞封存事件的舊實例。

## 大量改價、下架與封存

後台 SKU API 已支援新增、修改、改價、啟用與停用。`direction` 為 `up`、`down`，`action` 為 `publish`、`unpublish`、`archive`、`sku_deactivate`。依成功異動計數，排除版本衝突、回滾、重送與無變更請求。計數器只用低基數標籤；受影響的不同商品數、SKU、操作者與原因由審計明細確認。

降幅直方圖有限桶上界依序為 0.1、0.3、0.499999、0.7、0.899999。每個實例用 `mercato_catalog_price_drop_ratio_count` 增量減 `_bucket{le="0.499999"}` 或 `_bucket{le="0.899999"}` 的增量，再加總，恰好 50% 與 90% 均納入。上界與目標間不足百萬分之一的降幅也可能計入，須回查原價與新價。

| 監看項目 | 試跑告警窗口與門檻 |
| --- | --- |
| `mercato_catalog_price_changes_total{direction}`，調漲與調降合計，按方向查核 | 5 分鐘內改價 ≥ 50 次通知營運；核對是否為核准批次及其範圍 |
| `mercato_catalog_price_drop_ratio`，按同一 SKU 的（舊價 − 新價）／舊價計算降幅分布 | 5 分鐘內降幅 ≥ 50% 達 5 次，或單次降幅 ≥ 90%，立即通知營運與值班 |
| `mercato_catalog_status_changes_total{action}` | 5 分鐘內 `unpublish` 與 `archive` 合計 ≥ 20 次，或 `sku_deactivate` ≥ 50 次即警示；`publish` 另列供核對。P2 強制下架待狀態與指標落地後另列 |

收到告警，先從同一時窗的審計取得 actor、操作時間、前後值、reason 與 correlationId，按商品、SKU、操作者及批次來源彙整，比對變更單、排程、授權範圍及幣值單位（API 為分）。從 catalog 抽驗現價與狀態，再查 PDP、結帳及搜尋是否反映同一批變更。若無授權紀錄或影響仍擴大，請營運負責人暫停批次，必要時由 IAM 負責人限制帳號並保留證據。

經營運確認後，透過受權 API 以最新商品 `expectedVersion` 修正可逆的價格或下架狀態，保留原審計與修正紀錄；`ARCHIVED` 為終態，誤封存須逐筆交商品負責人決定後續處理。連續兩個 5 分鐘窗口低於門檻、受影響清單已對帳、買家回源與索引抽查均符合核准結果後解除告警。已核准的大批次也應記錄批次範圍與完成時間。

## P0b 壓測交接

以 100 萬筆 SKU 記錄硬體、商品／分類分布、併發與快取狀態，加入「關鍵字對應到大分類」及「每個商品 100 個 SKU、`size=100`」兩組案例，量測搜尋 API p95、5xx、索引寫入延遲與積壓。比較 P0a PostgreSQL 查詢計畫與 P0b OpenSearch 的相同請求和結果，驗證對外契約一致及 p95 < 300 ms；保留報告供門檻定案。[CAT-NFR-003 與 CAT-NFR-005](prd-srs.md)
