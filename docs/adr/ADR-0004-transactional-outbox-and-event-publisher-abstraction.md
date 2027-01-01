# ADR-0004：Transactional Outbox、Idempotent Inbox 與 EventPublisher 抽象

- **狀態**：Accepted
- **日期**：2026-12-28（2026-12-31 依已合併的程式修訂）
- **對應版本 / 階段**：`mercato` v1.5 / P0a（批次一第 2 項 PR #5 已合併；批次二第 4 項重送 API PR #15 與 Outbox 強化 PR #17 `bfb6def` 已合併）與 P2（Kafka 切換）
- **相關文件**：
  - [mercato.md](../mercato.md)（第三、六、七、八、十、十一節）
  - [p0a-test-plan.md](../p0a-test-plan.md)（第二節共通規則、第三節不變量 I7、第四節情境 9、第六節第 2 項驗收）
  - [p0a-batch1-acceptance.md](../qa/p0a-batch1-acceptance.md)（P0a 批次一驗收報告與 B1–B4 觀察）
  - [ADR-0002：模組化單體起步與微服務拆分觸發條件](ADR-0002-modular-monolith-first-and-split-criteria.md)
  - [ADR-0005：支付、逾時與取消競態仲裁及庫存單向收斂狀態機](ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md)
  - 實作參照：`mercato-core/libs/outbox-core/src/main/java/io/github/joe830507/mercato/libs/outbox/OutboxWriter.java`、`OutboxRelay.java`、`InProcessEventPublisher.java`、`OutboxRelayScheduler.java`、`OutboxReplayService.java`、`OutboxProperties.java`、`mercato-core/libs/outbox-core/src/main/resources/db/migration/outbox/V1__create_outbox_and_inbox_tables.sql`、`V2__create_outbox_partitions.sql`

---

## 背景與問題（Context）

在 [ADR-0001](ADR-0001-naming-schema-per-module-and-boundary-enforcement.md) 確立 Schema-per-Module 與禁止跨模組共用資料庫交易後，任何跨領域協作（例如 `ordering` 付款成功後通知 `inventory` 確認扣庫、`payment` 收到回調後通知 `ordering`、商品異動通知搜尋索引與前台快取失效）都必須透過非同步事件完成。

這帶來四個經典的分散式可靠性問題：

1. **雙寫遺失（Dual-Write Problem）**：若先提交業務資料庫交易再發送訊息（或呼叫其他模組），在兩個動作之間進程當機就會導致狀態已變但事件永不送出（情境 9）。
2. **至少一次投遞（At-Least-Once）的重複與亂序**：重試與多實例輪詢必然產生重複投遞；而 PostgreSQL 的 `FOR UPDATE SKIP LOCKED` 雖能解決多實例併發搶鎖，卻會讓同一結帳的較新事件跳過正在重試的較舊事件而**破壞因果順序**。
3. **跨階段演進成本**：P0a 不部署 Kafka，P2 則需切換至 Kafka/Redpanda 並對接 Go、Node.js、Python 異質語言服務。若事件信封綁定 Java 型別或業務層直接呼叫傳輸實作，P2 將面臨大規模重寫。
4. **時間相關測試的不確定性**：若 Outbox 重試排程或退避時間依賴資料庫 `NOW()` 與 `Thread.sleep`，在 CI 連續跑 20 輪故障測試時既緩慢又容易產生 Flaky Test。

---

## 決策（Decision）

### 1. Transactional Outbox ＋ Idempotent Inbox（`mercato_outbox` 共用基礎設施 Schema）

- **資料表歸屬與存取邊界**：
  - **P0a 模組化單體**：所有模組共用一個由 `libs/outbox-core` 獨佔管理與遷移的基礎設施 Schema **`mercato_outbox`**（包含 `outbox_events` 與 `processed_events`，DDL 見 [mercato.md](../mercato.md) 第八節）。領域模組**嚴禁直接對 `mercato_outbox` 下 SQL**，僅能透過 `OutboxWriter`（以 `Propagation.MANDATORY` 加入呼叫方既有本地 ACID 交易，確保業務狀態更新與事件寫入原子提交）與 `InboxGuard`（封裝去重檢查）存取。
  - **P2 微服務拆分**：當任一模組拆出為獨立服務與獨立資料庫時，該服務即透過 `libs/outbox-core` 各自持有專屬的 `outbox_events` 與 `processed_events` 表，領域程式碼無須變動。
- **消費端（Idempotent Inbox）**：每個消費者透過 `InboxGuard` 在同一個本地交易內以複合主鍵 `(consumer_group, event_id)` 嘗試寫入 `processed_events`（遇主鍵衝突即視為重複事件安全略過），再執行業務狀態變更，確保「至少一次投遞」收斂為「業務效果恰好一次（Effectively-Once）」。

### 2. `EventPublisher` 介面抽象、消費者隔離與故障防護（PR #5 已合併 ＋ 批次二強化）

在 `libs/outbox-core` 定義傳輸無關的 `EventPublisher` 介面：

- **P0a 實作（`InProcessEventPublisher`）**：由 `OutboxRelay` 定期撈取待發布事件，透過 `InProcessEventPublisher` 在單體內依 `topic` 路由給對應模組的消費者（沿用與 P2 完全相同的 Topic 名稱、事件信封與 Inbox 去重流程）。
  - **消費者交易隔離（`PROPAGATION_REQUIRES_NEW`）與 `25P02` 探針（PR #5）**：`InProcessEventPublisher` 將每次消費者呼叫包裹在獨立的 `PROPAGATION_REQUIRES_NEW` 交易中執行，確保消費者拋出例外只會回滾該消費者本地交易，絕不汙染外層 `OutboxRelay` 交易。回呼正常返回後，立即於同一交易連線執行 `SELECT 1` 探針，捕捉消費者吞掉 PostgreSQL SQL 例外導致交易進入 `25P02`（aborted）狀態的隱性故障，防止靜默提交已中止交易而誤將事件標為 `PUBLISHED`。
  - **無訂閱者保護與啟動時序閘門（PR #5）**：若目標 Topic 無任何註冊消費者（且無萬用訂閱者），`InProcessEventPublisher` 拋出 `NoEventSubscribersException`，讓事件走重試與 `FAILED` 告警而非靜默標為 `PUBLISHED` 遺失；同時 `OutboxRelayScheduler` 透過監聽 `ApplicationReadyEvent` 閘控自動輪詢，避免應用尚未完成全部消費者註冊前即開始撈取事件。
  - **`Throwable` 分級處理與錯誤訊息清理（PR #5）**：
    - `StackOverflowError` 視為可重試失敗，走正常退避重試直至 `FAILED` 而不向上重拋，避免卡死佇列或中斷排程。
    - 非 `StackOverflowError` 的致命 `VirtualMachineError`（例如 `OutOfMemoryError`）：先於交易內盡力執行 `handlePublishFailure()`，透過 `PollResult` 優先提交 `Tx1` 確保失敗計數或 `FAILED` 狀態落盤，接著在交易外遞增 `failedCounter` 後再向上重拋，兼顧資料不遺失與不吞掉 JVM 致命錯誤。
    - `formatError()` 主動剝除 `\u0000` 空字元（防止 PostgreSQL `TEXT` 欄位拒絕寫入）並截斷至 4,000 字元。
  - **不可重試消費端錯誤（`NonRetryableEventException`）與庫存指令業務拒絕之區隔（批次二）**：
    - 在專屬指令 Topic（如 `mercato.inventory.commands.v1`）上，消費者遇到無法透過重試自癒的契約或格式錯誤——包含**不認得的事件類型、未知的 `schemaVersion` 或格式損毀的 Payload**——時拋出 `NonRetryableEventException`，`OutboxRelay` 立即將事件轉為 `FAILED`（同時將 `outbox_partitions.status` 標記為 `BLOCKED`）並觸發告警，不再浪費 5 次自動重試，待修正後可透過人工重送恢復（註：訂閱領域事件 Topic 的消費者遇到與自身無關的事件類型則安全略過）。
    - 相對地，當 `mercato.inventory.commit_reservation` 指令命中已釋放（`RELEASED`）或找不到預留（`NOT_FOUND`）時，屬於狀態已分歧的業務拒絕，重送也不會改變結果（恢復須改走重新保留 `ReReserveAndCommit`）：消費者須**將該事件視為處理完成（不拋 `NonRetryableEventException`、不轉 `FAILED`）**，避免對同一 `checkoutId` 後續的 `mercato.inventory.cancel_restock` 造成 Head-of-Line 阻塞；同時寫入 `ERROR` 日誌、遞增 Prometheus 指標 `mercato_inventory_command_rejected_total` 並觸發告警，揭露訂單與庫存不一致。
- **P2 演進**：導入 Kafka/Redpanda 時，只需新增 Kafka 版 `EventPublisher` 實作並抽換 Spring Bean，將 `eventId`、`eventType`、`schemaVersion`、`traceparent` 同步抄寫至 Kafka Message Headers，所有領域模組程式碼維持零修改。未來若 DB Polling 成為瓶頸，亦可平滑升級為 Debezium CDC 讀取 WAL。

### 3. CloudEvents 1.0 標準跨語言事件信封

定義於 `libs/event-envelope`，完全不綁定 Java 類別名稱或框架序列化細節：

- **`eventId` 採 UUIDv7**：具備時間單調遞增特性，大幅降低 PostgreSQL 主鍵與 `processed_events` 的 B-tree 頁分裂（Page Split），並利於按時間區間排查。
- **金額與時間規範**：金額一律使用整數最小貨幣單位（`*AmountMinor`，例如 TWD 以分為單位或依幣別最小單位）搭配明確 `currency` 欄位，避免 JavaScript／Python 浮點數精度誤差；時間一律採用 UTC ISO-8601（尾綴 `Z`）。
- **版本與關聯追蹤**：攜帶 `schemaVersion`、`aggregateVersion`（防舊事件覆蓋新狀態）、`idempotencyKey`、`correlationId`、`causationId`，以及 W3C Trace Context 標準 `traceparent`，確保跨語言（Java → Kafka → Node.js / Go / Python）的 OpenTelemetry 分散式追蹤鏈不斷裂。

### 4. 寫入端序列化、純 `sequence_id` 單 Topic 保序與租約式分區頭表（`outbox_partitions`）

- **分區／排序鍵約定**：訂單與付款相關事件統一以 `checkout_id` 作為 `partition_key`（涵蓋未來多賣家拆單下的同一筆結帳生命週期）；其他領域事件使用各自 `aggregate_id`（如 `productId`）。
- **寫入端序列化與純 `sequence_id` 保序（PR #5 `V1` 已合併）**：
  - `outbox_events` 以單調遞增的 `sequence_id BIGINT GENERATED ALWAYS AS IDENTITY NOT NULL UNIQUE` 作為唯一排序依據，**不再依賴 `occurred_at`**。
  - `OutboxWriter.write()` 在 `INSERT` 前先以長度前綴鍵（`topic.length() + ":" + topic + ":" + partitionKey`）取得 PostgreSQL 交易範圍建議鎖 `pg_advisory_xact_lock(hashtextextended(:lockKey, 0))`，保證同一 `(topic, partition_key)` 的 `sequence_id` 分配順序嚴格等於交易提交順序，徹底免疫跨實例 `Clock` 偏移（clock skew）與「先寫入但較晚提交」造成的亂序。
  - **多鍵寫入排序防死鎖（QA 觀察 `B4`）**：若單一交易內需寫入多個不同的 `(topic, partition_key)`，呼叫端必須先依確定性字典順序排序後再依序呼叫 `OutboxWriter.write()`，避免併發交易反向鎖定導致死鎖回滾。
- **PR #5（`V1`）`NOT EXISTS` 基準方案與 `B1` 退化根因**：
  - PR #5 先以 `FOR UPDATE OF e SKIP LOCKED` 搭配同 `(topic, partition_key)` 的 `NOT EXISTS (... AND earlier.sequence_id < e.sequence_id)` 實作單 Topic 內嚴格保序，在 20 萬至 100 萬筆歷史資料的一般情境下每次認領約 1.7ms。
  - 然而在 [p0a-batch1-acceptance.md](../qa/p0a-batch1-acceptance.md) 的壓力測試中發現 `B1`：當 `pg_statistic` 統計資訊過期且有數千筆 `PENDING` 事件堆積於 `FAILED` 事件後方時，查詢規劃器會退化為掃描大量受阻列，每次認領飆升至數秒（5,000 筆受阻事件時達 6.8 秒；更新統計後降為 10ms）。
- **批次二 `B1` 根治方案：租約式短交易分區頭表（`mercato_outbox.outbox_partitions`，Flyway `V2`，PR #17 `bfb6def` 已合併）**：
  - 此 `V2` 分區頭表已於 **PR #17（`bfb6def`）** 交付合併（接續已合併的 PR #5 `V1`），搭配降低 `outbox_events` 自動統計門檻（`autovacuum_analyze_scale_factor = 0.02`、`autovacuum_analyze_threshold = 100`）。
  - **資料表與索引設計**：新增 `mercato_outbox.outbox_partitions`，主鍵為 `(topic, partition_key)`，欄位包含 `head_sequence_id`、`status`（`ACTIVE | BLOCKED | IDLE`）、`next_retry_at`、`lease_until`、`lease_owner`（fencing token）；建立極小的部分索引 `(head_sequence_id) WHERE status = 'ACTIVE'`。當分區因 `FAILED` 轉為 `BLOCKED` 時即徹底移出 `ACTIVE` 索引，無論後方堆積多少 `PENDING` 事件，Relay 認領耗時皆維持常數級。
  - **為何採「租約式三段短交易」而非在單一長交易內持有 `outbox_partitions` 行鎖**：若 `OutboxRelay` 在執行 `InProcessEventPublisher`（`Tx2`）期間持續持有 `outbox_partitions` 的 `FOR UPDATE` 行鎖，一旦消費者在 `Tx2` 內向**同一個 `(topic, partition_key)`** 寫入新事件，`Tx2` 會阻塞等待 `Tx1` 釋放 `outbox_partitions` 行鎖，而 `Tx1` 在 Java 執行緒內同步等待 `Tx2` 返回，形成單執行緒鎖反轉死鎖；此外，慢速消費者也會阻擋同 Key 的並發業務寫入，並讓單一 Relay 執行緒同時佔用 2 條連線。改採三段非重疊短交易後，消費期間完全不持有任何 DB 鎖：
    1. **`Tx1a`（Claim Lease，<1ms）**：執行 `SELECT ... FROM mercato_outbox.outbox_partitions WHERE status = 'ACTIVE' AND next_retry_at <= :now AND (lease_until IS NULL OR lease_until <= :now) ORDER BY head_sequence_id ASC LIMIT 1 FOR UPDATE SKIP LOCKED`，以注入的 `Clock` 設定 `lease_until = now + leaseDuration` 與 `lease_owner = workerToken` 後**立即 COMMIT**，在呼叫消費者前釋放行鎖。
       - **過期租約重試計數（D2）**：當 `Tx1a` 接管已過期的投遞租約（`lease_until IS NOT NULL AND lease_until <= :now`）時，會對對應事件遞增 `retry_count`（若該 head 事件已為 D3 重查用的 `PUBLISHED` 狀態則略過不計）；一旦 `retry_count + 1 > maxAutoRetries`（預設最多 6 次投遞嘗試，即首次＋5 次自動重試），直接於 `Tx1a` 轉為 `FAILED`／`BLOCKED` 並清除租約，於交易提交後遞增 `mercato_outbox_failed_total` 指標與輸出 `ERROR` 結構化日誌，防止反覆崩潰的毒藥事件無限佔用租約。
    2. **`Tx2`（Consumer Execution，`PROPAGATION_REQUIRES_NEW`）**：在零 `outbox_partitions` 鎖狀態下執行 `eventPublisher.publish(event)`。消費者寫入同 `(topic, partition_key)` 與並發業務寫入皆立即通過無阻塞，且每個 Relay 執行緒同一時間只持有 1 條 DB 連線（徹底消除 HikariCP 雙連線爭用）。
    3. **`Tx1b`（Complete / Fail，<1ms）**：對 `outbox_partitions` 加 `FOR UPDATE` 並校驗 fencing token（`lease_owner = workerToken AND head_sequence_id = seq`）：
       - **成功**：將該筆 `outbox_events` 標記為 `PUBLISHED`，將 `head_sequence_id` 推進至下一筆 `PENDING`/`FAILED` 事件（對應設為 `ACTIVE`/`BLOCKED`），並清除 `lease_until`／`lease_owner`。若查詢無後續待處理事件而欲將分區轉為 `IDLE`，則嘗試**非阻塞**的 `pg_try_advisory_xact_lock`：取得成功才轉為 `IDLE`；若鎖正由併發的 `OutboxWriter` 持有（busy），則僅將當前事件標記為 `PUBLISHED`、清除租約，並維持 `ACTIVE` 延後 `idleRecheckDelay`（預設 `200ms`）再重查，讓其他分區鍵立即繼續處理，絕不阻塞 Relay 執行緒。
       - **重試**：更新 `outbox_events` 與 `outbox_partitions.next_retry_at`，清除租約。
       - **`FAILED` 或 `NonRetryableEventException`**：將 `outbox_events` 標記為 `FAILED`，將 `outbox_partitions.status` 標記為 `BLOCKED` 並清除租約（使該分區完全脫離 `ACTIVE` 部分索引）。
  - **無死鎖鎖階層、非阻塞建議鎖與崩潰復原**：
    - `OutboxWriter`：`pg_advisory_xact_lock(topic, partition_key)` → `INSERT outbox_events` → 先以**非鎖定** `SELECT status` 檢查 `outbox_partitions`（若已為 `ACTIVE` 或 `BLOCKED` 即跳過 UPSERT，避免對熱分區產生不必要的列鎖競爭）→ 僅在分區不存在或為 `IDLE` 時才執行 `INSERT ... ON CONFLICT DO UPDATE outbox_partitions` 將其推進為 `ACTIVE`。須注意：上述 `pg_advisory_xact_lock` 與（於分區缺失或 `IDLE` 時觸發的）`outbox_partitions` 行鎖皆**持續持有至呼叫端業務交易提交（或回滾）為止**，因此若呼叫端為長交易，兩者會隨業務交易全程持有；但因 `OutboxRelay` 正常投遞路徑（`Tx1a`／`Tx1b`）絕不取得阻塞式 advisory lock，雙方不會形成互鎖。唯一例外是 `reconcileMissingPartitions()`：它依 `ORDER BY topic, partition_key` 補建分區，若撞上以相反順序寫入多個鍵的業務交易，仍可能死鎖。此時 PostgreSQL 會中止其中一方，**可能是對帳工作，也可能是業務交易**，取決於哪一方先等滿 `deadlock_timeout` 並偵測到循環（2026-12-31 以 PostgreSQL 18.7 實測，兩種結果都出現過）。對帳工作被中止時由下一輪排程重做；業務交易被中止時整筆回滾，由呼叫端重試。避免方式是多鍵寫入一律依固定順序（見下方「多鍵寫入排序紀律」）。
    - `OutboxRelay`：**絕不取得阻塞式 `pg_advisory_xact_lock`**；僅於 `Tx1a`、`Tx1b` 短暫鎖定 `outbox_partitions`，並僅在嘗試將已排空分區轉為 `IDLE` 時使用**非阻塞 `pg_try_advisory_xact_lock`**（若繁忙則標記當前事件為 `PUBLISHED`、清除租約並延後 `idleRecheckDelay = 200ms` 重查）。
    - `OutboxReplayService`：鎖定 `outbox_partitions` 並將 `BLOCKED` 翻回 `ACTIVE`（連同 `FAILED -> PENDING` 重設）。
    - **消費途中崩潰**：`lease_until` 依注入的 `Clock` 確定性過期後，由其他 Relay 實例在 `Tx1a` 自動接管並計入過期租約重試次數（D2）；重複投遞由 `InboxGuard` 確保冪等；`Tx1b` 的 `lease_owner` fencing token 驗證防止遲來的舊實例覆寫已被接管的分區狀態。
  - **`V1 -> V2` 升級程序與孤兒分區對帳（D1）**：
    - **停機升級（Stop-the-World）**：`V1 -> V2` 必須採取**停機升級**程序——先停止所有舊版 `V1` 應用實例 → 執行 Flyway `V2` 遷移與既有 `PENDING`/`FAILED` 事件之 `outbox_partitions` 回填 → 再啟動新版 `V2` 應用實例。**不支援** `V1` 與 `V2` 並存混寫（未來若需零停機切換，必須採用 Expand-Contract 兩階段部署）。
    - **`reconcileMissingPartitions()` 異常兜底**：`OutboxRelayScheduler` 於啟動完成（`ApplicationReadyEvent`）與低頻排程（預設 `reconcileInterval = 5m`）執行 `OutboxRelay.reconcileMissingPartitions()`，依確定性順序 `ORDER BY topic, partition_key` 補建或喚醒漏掉的 `outbox_partitions` 紀錄；當修復筆數 `> 0` 時輸出 `WARN` 日誌。此機制**嚴格定位為異常孤兒事件的兜底防護**（例如人工改庫或偵測未停乾淨的舊實例），**而非**滾動升級機制。
- **順序保證的精確邊界（P0a 與 P2 完全對齊）與專屬庫存指令 Topic（`mercato.inventory.commands.v1`）**：
  - **專屬庫存指令 Topic**：將庫存指令自領域事件 Topic `mercato.order.events.v1` 獨立拆出至 **`mercato.inventory.commands.v1`**（`partitionKey = checkoutId`，發布者 `ordering`，消費者 `inventory`），承載三種指令事件（`data` 皆為 `{ checkoutId }`，由訂單狀態轉換在同一本地交易寫出）：
    - `mercato.inventory.commit_reservation`（訂單由待付款轉已付款）
    - `mercato.inventory.release_reservation`（未付款的訂單逾時或取消）
    - `mercato.inventory.cancel_restock`（已付款的訂單進入取消中）
  - **拆分理由（隔離 Head-of-Line 阻塞）**：`mercato.order.events.v1` 由 `cart`、`payment` 及 P3 後的下游服務消費；將庫存指令隔離到專屬的 `mercato.inventory.commands.v1` 後，即使 `cart` 或其他下游消費者在 `mercato.order.events.v1` 上發生 `FAILED`／`BLOCKED`，也絕不會對同一 `checkoutId` 的庫存指令造成 Head-of-Line 阻塞。
  - **2027-01-02 補註（[ADR-0016](ADR-0016-checkout-lease-and-single-payment-decision.md)）**：退款依相同理由改走專屬的 `mercato.payment.commands.v1`（`partitionKey = checkoutId`，發布者 `ordering`，消費者 `payment`）。`payment` 不再訂閱 `mercato.order.events.v1`。
  - **保證範圍**：排序與分區皆以 `(topic, partition_key)` 為作用域，直接對應 P2 Kafka 的「單一 Topic 內單一 Partition 保序」語意（例如 `mercato.inventory.commands.v1` 內對同一 `checkoutId` 發出的 `mercato.inventory.commit_reservation` 一定早於後續的 `mercato.inventory.cancel_restock`）。
  - **避免跨 Topic 誤阻斷**：加上 `topic` 維度後，單一 Topic（例如 `mercato.order.events.v1` 或 `mercato.payment.events.v1`）的 `FAILED`／`BLOCKED` 事件不會對同一 `checkoutId` 的另一個 Topic（例如 `mercato.inventory.commands.v1`）造成 Head-of-Line 阻塞。
  - **不保證跨模組／跨 Topic 順序**：無論是 P0a 共用表依 `(topic, partition_key)` 輪詢，或 P2 切換至 Kafka/Redpanda 的獨立 Topic，**跨模組／跨 Topic 之間絕不保證到達順序**。跨模組的一致性與最終收斂完全仰賴 **Order 單一本地交易狀態 CAS**、**消費端冪等 Inbox（`processed_events`）**，以及 **`inventory` 單向收斂狀態機**（見 [ADR-0005](ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md)）。

### 5. `FAILED` 阻塞告警與兩階段人工重送交付

- **失敗升級與告警（P0a 告警定義）**：每筆事件在首次投遞加上最多 **5 次自動重試**（可設定、採指數退避）仍失敗後，狀態轉為 `FAILED`，同時遞增 Prometheus 指標 `mercato_outbox_failed_total` 並輸出 `ERROR` 結構化日誌觸發告警。在 P0a 階段，**告警**明確定義為：該筆 `ERROR` 日誌可在 Loki 查詢得到，且 Grafana 已配置依 `mercato_outbox_failed_total` 指標或 `FAILED` 筆數觸發的告警規則。
- **刻意維持同 `(topic, partition_key)` 阻塞**：事件轉為 `FAILED` 後，同一 `(topic, partition_key)` 的後續事件持續等待而不跳過，以防止因果順序錯亂（不同 `topic` 或不同 `partition_key` 的事件完全不受影響）。
- **兩階段重送交付**：
  1. **P0a 批次一（第 2 項）**：完成領域層人工重送邏輯——僅允許將 `FAILED` 狀態的事件重設為 `PENDING`、`retry_count = 0`，並由注入的 `Clock` 寫入新的 `next_retry_at`；任何重複投遞由消費端 Inbox 去重兜底。
  2. **P0a 批次二（第 4 項，PR #15 已合併）**：隨 Keycloak 員工身份認證、RBAC 權限與後台審計紀錄就緒，已於 PR #15 正式交付並對外開放 `GET /api/v1/admin/outbox/events?status=FAILED`（權限點 `outbox:event:read`，`SUPER_ADMIN` 與 `OPS_ADMIN` 皆可查詢）與 `POST /api/v1/admin/outbox/{eventId}/replay`（權限點 `outbox:event:replay`，限 `SUPER_ADMIN`；僅接受 `FAILED`，其他狀態回 `409`，不存在回 `404`），確保授權存取與完整操作審計軌跡。

### 6. 全面注入 `Clock`，業務條件 SQL 禁止使用 `NOW()`

- 所有時間判定與重試排程一律由應用層透過注入的 `java.time.Clock` 取得並作為參數傳入 SQL。
- `outbox_events.next_retry_at` 不設資料庫預設值 `DEFAULT NOW()`，寫入與重試更新皆須由應用層明確傳入 `Clock.instant()`；業務查詢條件嚴禁直接使用 SQL `NOW()` 或 `CURRENT_TIMESTAMP`，確保測試可完全以可控假時鐘確定性推進時間，零 `Thread.sleep`。

---

## 放棄的方案與取捨理由（Alternatives Considered & Rejected）

| 放棄方案 | 放棄理由 |
| :--- | :--- |
| **業務交易提交後直接發送 Spring `ApplicationEvent`（或 `@TransactionalEventListener(AFTER_COMMIT)`）** | 若進程在 DB Commit 完成後、事件監聽器執行前崩潰（或監聽器執行一半當機），記憶體中的事件將永久遺失，無法滿足情境 9 的故障復原要求，也無法平移到 P2 的跨服務通訊。 |
| **P0a 直接導入 Debezium CDC + Kafka Connect** | 在單體開發初期就引入 Kafka、Connect 與 Debezium 邏輯複製槽，大幅增加本機環境資源消耗與 CI 維運複雜度；Outbox 表結構已與 CDC 相容，待 P2 確認 Polling 成為瓶頸再升級更具成本效益。 |
| **僅用 `FOR UPDATE SKIP LOCKED` 而不加 `(topic, partition_key)` 保序機制** | 當某筆結帳的第 1 筆事件因短暫異常進入退避重試時，第 2 筆事件會被其他 Relay 實例搶先送出，導致同 Topic 同結帳事件亂序；透過寫入端 advisory lock ＋ `sequence_id` 搭配 `outbox_partitions` 租約式分區頭表即可維持嚴格單 Topic 保序且不誤阻斷其他 Topic。 |
| **在單一長交易內持有 `outbox_partitions` 的 `FOR UPDATE` 行鎖直到消費者執行完成** | 若單體內消費者於 `Tx2`（`REQUIRES_NEW`）對同一個 `(topic, partition_key)` 寫入新事件，會與外層 `Tx1` 形成單執行緒鎖反轉死鎖；同時慢速消費者會阻塞同 Key 的並發業務寫入並加倍佔用 HikariCP 連線。改為 `Tx1a`（認領租約）→ `Tx2`（無鎖消費）→ `Tx1b`（fencing token 完成／失敗）三段短交易即可徹底避免。 |
| **事件失敗 5 次後直接移出佇列並放行後續事件** | 雖可避免單一 `partition_key` 的 Head-of-Line 阻塞，但會導致後續事件在缺少前置狀態的情況下執行或被錯誤拒絕，增加資料不一致風險。由於 `partition_key` 粒度細至單一 `checkout_id`，單筆故障不會波及其他買家，阻斷並立即告警重送是更安全的取捨。 |
| **在事件 Payload 使用 Java 序列化的 `BigDecimal` 或框架預設型別** | P3 將導入 Go、Node.js 與 Python 消費者，跨語言反序列化若缺乏明確的整數最小單位與標準信封規範，極易引發金額精度或型別解析錯誤。 |

---

## 影響與約束（Consequences & Guardrails）

### 正向影響

- 任何時間點中斷或砍掉進程，事件都不會遺失，重啟後自動收斂（滿足不變量 I7 與情境 9）。
- 多實例同時輪詢安全且保持同一模組內同一結帳順序，具備水平擴展能力。
- 跨階段演進平滑：P0a 到 P2 的訊息傳輸切換對領域業務層透明。
- 全面注入 `Clock` 讓所有退避重試、超時與寬限期測試可在毫秒級確定性完成。

### 成本與約束

- **Head-of-Line 風險治理與告警冗餘**：單一 `(topic, partition_key)` 進入 `FAILED`／`BLOCKED` 會阻塞該筆結帳於該 Topic 的後續事件，因此 `mercato_outbox_failed_total` 告警（建議另搭配 `FAILED` 筆數查詢，避免 OOM 寫日誌當下漏增指標，見 QA `B2`）與人工重送流程屬於必要運維配套；同時建議容器部署配置 `-XX:+ExitOnOutOfMemoryError` 由平台自動重啟（見 QA `B3`）。
- **多鍵寫入排序紀律**：單一交易若需寫入多個 `(topic, partition_key)`，必須按固定順序寫入以避免 advisory lock 死鎖（見 QA `B4`）。
- **資料庫寫入放大與空間管理**：每筆跨模組狀態變更都會多寫一筆 `outbox_events` 與一筆 `processed_events`，未來在 P0b/P2 需規劃已發布與已處理紀錄的定期歸檔或分區清理（Retention Policy）。
- **SQL 紀律**：開發者不得在業務條件 SQL 中偷寫 `NOW()`／`CURRENT_TIMESTAMP`，必須透過 Code Review 與可控時鐘測試把關。
- **已知限制（Known Limitations）**：
  - **`REPEATABLE READ` 隔離等級**：業務交易若改用 `REPEATABLE READ`，依併發時序有兩種問題（2026-12-31 以 PostgreSQL 18.7 實測）：① 快照看到分區是 `IDLE`，而該列在快照之後被別人改過，UPSERT 會觸發 `40001`（serialization failure）；② 快照看到舊的 `ACTIVE` 而略過 UPSERT，但分區其實已轉為 `IDLE`，交易雖提交成功，事件要等到最多約 5 分鐘後的 `reconcileMissingPartitions()` 才被喚醒。因此 `mercato` 統一採用 PostgreSQL 預設的 **`READ COMMITTED`**。
  - **極端多鍵長交易（~100+ distinct `partition_key`s）**：若單一未提交長交易同時橫跨約 100 個以上不同的 `partition_key` 寫入事件，其全程持有的多個 advisory lock 會使 `OutboxRelay` 在該批分區反覆命中 `idleRecheckDelay` 重查配額，**導致其他無關分區鍵的投遞停滯（stall），直到該長交易結束（提交或回滾）**。此屬極端反模式（`mercato` 所有業務交易皆為單鍵短交易）；未來若有真實需求，可再導入重查退避（recheck backoff）或單批配額排除機制。

---

## 驗證方式與重新評估門檻（Verification & Revisit Triggers）

### 驗證方式

- **P0a 第 2 項驗收測試（PR #5 已通過，見 [p0a-batch1-acceptance.md](../qa/p0a-batch1-acceptance.md)）**：
  - 在交易提交前、認領後、消費中、消費提交後各中斷點強制中止進程，驗證重啟後零遺失、不重複生效（2,900 筆壓測零遺失、零重複、零亂序）。
  - 多實例併發寫入與輪詢（含同毫秒 2,000 筆、先寫入較晚提交與 50ms 時鐘落後），驗證同一 `(topic, partition_key)` 嚴格依 `sequence_id` 有序且不重複處理。
  - 注入連續失敗、吞掉 SQL 例外（`25P02`）、無訂閱者、`StackOverflowError` 與 `OutOfMemoryError`，驗證皆正確重試至 `FAILED`、`mercato_outbox_failed_total` 遞增、輸出 `ERROR` 日誌且不卡死其他分區。
  - 驗證人工重送僅接受 `FAILED`、重設 `retry_count = 0` 與 `next_retry_at` 取自 `Clock`，且重送後 Inbox 正確去重。
- **P0a 批次二已合併驗收項目（PR #12、PR #13、PR #15、PR #17）**：
  - 已於 **PR #17（`bfb6def`）** 驗證 `V2` `outbox_partitions` 租約式三段短交易：在 5,000 筆受阻事件與過期統計下認領維持毫秒級（解除 `B1`）；消費者於 `Tx2` 寫入同 `(topic, partition_key)` 無死鎖；`Tx1b` 轉 `IDLE` 遇併發 `OutboxWriter` 時透過非阻塞 `pg_try_advisory_xact_lock` 與 `idleRecheckDelay`（200ms）不阻塞其他分區；`Tx2` 當機後租約依 `Clock` 過期可被他實例接管、遞增 `retry_count` 並在超過 `maxAutoRetries` 上限時直接轉 `FAILED`／`BLOCKED`（D2），且舊實例以過期 `lease_owner` 寫回時遭 fencing 拒絕；`reconcileMissingPartitions()` 正確補建孤兒分區並輸出 `WARN`。
  - 已於 **PR #12／PR #13** 驗證 `mercato.inventory.commands.v1` 專屬指令通道隔離與快速失敗：`mercato.order.events.v1` 上 `cart` 等消費者 `FAILED` 不阻斷同一 `checkoutId` 的庫存指令；未知事件類型／版本／格式損毀拋出 `NonRetryableEventException` 不耗費 5 次重試即轉為 `FAILED`／`BLOCKED` 並輸出 `ERROR` 日誌與遞增 `mercato_outbox_failed_total`；`mercato.inventory.commit_reservation` 命中 `RELEASED` 或 `NOT_FOUND` 時完成事件不阻塞後續 `cancel_restock`，並記錄 `ERROR` 日誌與遞增 `mercato_inventory_command_rejected_total`。main 目前的 Grafana 規則只涵蓋 `iam` 與商品事件的 topic，**庫存指令 topic 的 `FAILED` 與 `mercato_inventory_command_rejected_total` 還沒有告警規則**，由模組三的觀測工作補上（見[庫存設計](../design/inventory.md)第十節）。
  - 已於 **PR #15** 驗證重送與查詢 API 權限：買家與 `OPS_ADMIN`（原 `OPERATOR`）呼叫 `POST /api/v1/admin/outbox/{eventId}/replay` 皆回 `403` 並寫入 `DENIED` 審計，只有 `SUPER_ADMIN`（原 `ADMIN`）呼叫成功並寫入 `recordSuccess` 審計紀錄（非 `FAILED` 回 `409`、不存在回 `404`）；`GET /api/v1/admin/outbox/events?status=FAILED` 則兩種角色都可查詢。

### 重新評估門檻

- **從 Polling 切換至 Debezium CDC**：當 P0b/P2 壓測顯示 Outbox Polling 延遲 p95 持續超過 **2 秒**，或輪詢查詢消耗超過主庫 **20%** CPU / IOPS 時，將讀取端切換為 Debezium CDC 讀 PostgreSQL WAL。
- **表膨脹治理**：當 `outbox_events` 或 `processed_events` 單表超過數千萬筆且影響索引快取命中率時，導入依時間分區（PostgreSQL Partitioning）與自動清理排程。
