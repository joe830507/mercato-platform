# 模組三：庫存管理（Inventory）整體驗收紀錄

2027-01-02 UTC，QA 獨立驗收。基準 `705d7900b271fa2e3d5cb6478711d5cb700877e4`（`origin/main`，包含 B1～B6：`#89`、`#93`、`#98`、`#103`、`#105`、`#112`；Grafana 告警：`#110`；另涵蓋 B1 前既有庫存基礎 `#6`、`#13`、`#69` 與購物車用共用批次查詢 `findStocks` `#111`）。[驗收計畫](../../inventory/qa-test-plan.md)｜[需求追蹤矩陣](../../inventory/qa-rtm.md)｜[系統分析與設計](../../design/inventory.md)

**結論：`INV-QA-01`～`INV-QA-18` 當期可驗證範圍皆通過、無缺陷；`INV-QA-19` 指標、告警、日誌與個別 trace 查詢通過；跨事件 Trace 串聯為已知缺口，待補上後重驗（已排於 OR4 前補齊）。**
未到階段項目（不列為失敗）：`INV-QA-07` 情境 B（待 `ordering` 實作正式 `CheckoutOrderLookup` 端到端反查）、`INV-QA-03`/`04`/`06`/`08`/`16` 中需由 `ordering`/`payment` 串接之跨模組端到端結帳／退款子條件，以及 `INV-QA-20`（P1 後台前端 SPA、P0b k6 壓測、P1/P2 多倉／賣家隔離／時間分區表）。公開紀錄已去敏，不含任何真實信箱、密碼、Token 或密鑰。

---

## 一、測試環境與驗證方式

### 1. 自動化測試與規則檢查（Maven Testcontainers＋ArchUnit／Spring Modulith＋promtool）

- **工具版本**：JDK `25.0.4.1`、Maven Wrapper（`mvnw.cmd`）、PostgreSQL `18.7-alpine`（Testcontainers）、Redis `7-alpine`（Testcontainers）、`prom/prometheus:v3.15.0`（`promtool`）。
- **全模組測試**（`.\mvnw.cmd -pl modules/inventory,arch-tests,libs/outbox-core -am test`，耗時 12m 11s，**0 failures、0 errors、0 skipped**）：
  - `mercato-inventory`：**235** 案（`InStockQueryTest` 5、`InventoryCommandConsumerTest` 18、`InventoryMetricsTest` 4、`InventoryMonitoringTest` 9、`JooqCodegenTest` 1、`OrphanReservationScanTest` 26、`ReservationConcurrencyTest` 22、`ReservationLifecycleTest` 115、`ReservationTest` 11、`StockAdjustmentTest` 4、`StockLedgerMigrationTest` 3、`StockWriteRulesTest` 17）
  - `mercato-app`：**449** 案（含 `AdminStockIntegrationTest` 10、`InventoryAvailabilityIntegrationTest` 20、`InventoryModuleWiringTest` 3、`OrphanScanSwitchIntegrationTest` 3 等）
  - `mercato-outbox-core`：**34** 案；`mercato-observability-starter`：**48** 案；`mercato-iam`：**273** 案；`mercato-catalog`：**85** 案；`mercato-search`：**139** 案；`mercato-event-envelope`：**4** 案
  - `mercato-arch-tests`：**14** 案（`ModuleArchitectureTest` 14，ArchUnit＋Spring Modulith 全綠）
- **Grafana 告警規則單元驗證**（`python mercato-infra/local/grafana/test_inventory.py`）：7 條規則、24 組 promtool 案例全數 `SUCCESS`。

### 2. 獨立隔離實機與 LGTM 觀測堆疊（`qainv`）

- **建置**：於基準 `705d790` 以 `-pl app -am -DskipTests package` 產出 `mercato-app-0.1.0-SNAPSHOT-exec.jar`。
- **完全隔離堆疊**：獨立 Compose 專案 `qainv`（獨立容器 `qainv-postgres`、`qainv-redis`、`qainv-keycloak`、`qainv-mailpit`、`qainv-otel-lgtm`、獨立卷 `qainv-*` 與網路 `qainv_default`），所有主機連接埠僅綁定 `127.0.0.1` 且避開 `8080` 與既有 `mercato-*` 預設埠（API `28890`/`28891`、PG `25433`、Redis `26380`、Keycloak `28182`/`29002`、Mailpit `28026`、Grafana `23002`、Loki `23102`、Tempo `23202`、Prometheus `29092`、OTLP `24319`/`24320`）。
- **應用啟動參數**：`MERCATO_AUTHORIZATION_SOURCE=database`、`MANAGEMENT_TRACING_SAMPLING_PROBABILITY=1.0`，搭配隔離測試 realm 副本與合成測試帳號驗證真實 JWT 簽章與資料庫授權（含 `DISABLED` 停權帳號回 `403 ACCOUNT_NOT_ACTIVE`）。
- **故意改壞資料隔離**：`INV-QA-11`（`StockLedgerMigrationTest`、`InventoryMonitoringTest`）與 `INV-QA-19`（`Inventory reconcile-mismatch`）均於**獨立且用完即丟的資料庫**（如 `qainv_broken`，測畢即 `DROP DATABASE`）執行，不汙染主測試資料庫，且**不適用**「每案結束帳實核對為 0 列」規則；主測試庫 `qainv` 於實測前中後執行[設計 §十一](../../design/inventory.md#十一帳實核對)兩句帳實核對 SQL 皆為 **0 列**。

---

## 二、逐案驗收結果（`INV-QA-01`～`INV-QA-20`）

下表縮寫：`AST`=AdminStockIntegrationTest、`IAI`=InventoryAvailabilityIntegrationTest、`IMW`=InventoryModuleWiringTest、`OSS`=OrphanScanSwitchIntegrationTest、`ISQ`=InStockQueryTest、`ICC`=InventoryCommandConsumerTest、`IMT`=InventoryMetricsTest、`IMN`=InventoryMonitoringTest、`ORS`=OrphanReservationScanTest、`RCT`=ReservationConcurrencyTest、`RLT`=ReservationLifecycleTest、`RT`=ReservationTest、`SAT`=StockAdjustmentTest、`SLM`=StockLedgerMigrationTest、`SWR`=StockWriteRulesTest、`MAT`=ModuleArchitectureTest。

| 案例 | 當期判定 | 驗證依據與實測證據（均 UTC） |
| --- | --- | --- |
| INV-QA-01 | 通過 | `IAI.anonymousCallerLearnsOnlyWhetherEachSkuIsInStock`、`AST.stockAndLedgerPaging`、`RT.skuWithoutStockRecordIsOutOfStock`＋實機驗證：`mercato_inventory.stock` 欄位為 `sku_id,seller_id,available_qty,reserved_qty,created_at,updated_at`（無 `warehouse_id`）；新 SKU 未入庫前匿名公開查詢回 `inStock: false` 且不含數量、`Cache-Control: no-store`，後台單一查詢回 `0/0/0`、`updatedAt: null`，正向調帳 `+10` 後公開查詢轉 `inStock: true`。 |
| INV-QA-02 | 通過 | `AST.distinctBatchLimitAndDenialAfterRollback`、`AST.stockAndLedgerPaging`、`AST.readsDoNotBlockAndTimedOutWritesCanRetry`、`ISQ.doesNotWaitForAStockRowLock`＋實機驗證：批次查詢 1～100 去重保序、101／缺參數／空項／非法字元回 `400 INVALID_REQUEST`；單一查詢不存在回 `404`；另一連線 `FOR UPDATE` 持鎖下讀取不阻塞；皆含 `Cache-Control: no-store` 與 `X-Correlation-Id`。 |
| INV-QA-03 | 通過（當期模組範圍） | `RT.oneShortLineLeavesNothingReserved`、`RT.everyShortSkuIsReportedWhateverItsPosition`（31 種非空缺貨組合含無庫存列 SKU）、`RCT.everyLoserOfTheLastItemsSeesAllShortSkus`（200 併發搶兩件最後庫存）、`RCT.refusedCheckoutsNeverMakeAvailableStockLookShort`、`RCT.restockingDuringTheAttemptStillGivesAConsistentAnswer`。跨模組結帳 HTTP `409 OUT_OF_STOCK` 與加購物車不預留待 `ordering` 交付後補驗。 |
| INV-QA-04 | 通過（當期模組範圍） | `RT.invalidRequestsAreRejectedBeforeTouchingStock`、`RT.sameLinesInAnotherOrderAreAReplay`、`RT.differentLinesForTheSameCheckoutAreRefused`、`RLT.releasedCheckoutCannotReserveAgain`、`SWR.quantityPerLineIsLimitedAndDeadlineRequired`；確認 `ReservationLine` 建構子僅檢核 `quantity > 0`，99 件上限置於 `reserve` 入口。單次結帳 50／51 種 SKU 上限待 `ordering` 補驗。 |
| INV-QA-05 | 通過 | `RLT.transitionTable`（5×4 狀態轉換矩陣）、`RLT.anyOrderContainingCancelRestockEndsFullyRestocked`（90 種雙倍亂序排列）、`RLT.closingAnUnknownCheckoutBlocksALateReservation`、`RLT.takingStockForAnUnknownCheckoutIsReported`、`SWR.statusUpdateRequiresTheExpectedStatus`（CAS 條件更新檢核）。確認 `cancelRestock` 可由任意狀態進入終態 `CANCELLED_RESTOCKED`。 |
| INV-QA-06 | 通過（當期模組範圍） | `RLT.reacquireIsAllOrNothingWhenPartOfTheStockWasSold`、`RLT.reacquireNeverCommitsACheckoutThatHadNoLines`、`RLT.lateReleaseCannotFreeReacquiredStock`、`RCT.concurrentCommitAndCancelRestockAlwaysEndRestocked`、`RCT.mixedCommandsOnOverlappingSkusStayConsistent`、`RT.everyTimestampComesFromTheInjectedClock`。15 分鐘逾時排程與寬限期缺貨自動退款端到端待 `ordering`／`payment` 補驗。 |
| INV-QA-07 | 通過（情境 A；情境 B 未到階段） | `ORS` 26 案（`scansOnlyWhatIsBothOldAndLongOverdue` 雙門檻分開與 ±1 ms 邊界、`settlesByTheStateOfTheOrder` 6 狀態、`aFailedLookupNeverReleasesStock` 拋錯／回 null／漏列均不誤放、`aFullPageOfSkippedReservationsDoesNotHoldBackTheNext` 101 筆跳頁、`holdsNeitherTransactionNorLockWhileAskingOrdering`、`anAnswerOutdatedByReacquireChangesNothing`、`oneFailureDoesNotStopTheRest`、`instancesScanningTogetherSettleEachReservationOnce`）＋`OSS` 3 案（開關預設關閉、開啟卻缺 `CheckoutOrderLookup` Bean 啟動失敗、補入 Bean 後正常啟動）。**情境 B（正式 `CheckoutOrderLookup` 端到端反查）未到階段（待 `ordering`）。** |
| INV-QA-08 | 通過（當期模組範圍） | `RCT.oneThousandBuyersCompeteForTheLastItem`（1,000 執行緒 × 5 輪，每輪 1 成功、999 `OUT_OF_STOCK`、0 超賣）、`RCT.oppositeLineOrdersNeverDeadlock`（100 輪反序無死鎖）、`RCT.bothLineOrdersWaitOnTheSameSkuWhileHoldingNothingElse`、`RCT.mixedCommandsOnOverlappingSkusStayConsistent`。HTTP 端關閉限流 1,000 併發搶購待 `ordering` 補驗。 |
| INV-QA-09 | 通過 | `SWR.waitingForALockGivesUpAfterThreeSeconds`（`reserve`/`adjust`/`command` 等鎖逾時 3s 並遞增 `mercato_inventory_lock_timeouts_total`、釋鎖後原鍵可重試）、`SWR.waitsAreBoundedInsideACallersTransactionToo`（`lock_timeout=3s`、`statement_timeout=5s`、`transaction_timeout=10s`）、`SWR.slowLocksOneAfterAnotherEndTheWholeTransaction`（5 SKU 各等 2.5s 累計超 10s 整筆回滾）、`AST.readsDoNotBlockAndTimedOutWritesCanRetry`（503 與重試）、`AST.inactiveAndArchivedAreAdjustableButSellerMismatchIsAnInternalError`（賣家不一致 500）、`AuthorizationOutageIntegrationTest`／`DatabaseSocketTimeoutIntegrationTest`。 |
| INV-QA-10 | 通過 | `SWR.everyMovementRecordsQuantitiesActorAndCorrelationId`、`SWR.ledgerCannotBeChangedOrEmptied`、`AST.stockAndLedgerPaging`＋實機驗證：`pg_trigger` 確認 `trg_stock_movement_prevent_mutation:O` 與 `trg_stock_movement_prevent_truncate:O` 皆啟用；`UPDATE`、`DELETE`、`TRUNCATE stock_movement`、`TRUNCATE stock CASCADE` 四者皆遭 `append-only` 拒絕；游標分頁正確且跨 SKU／竄改游標回 `400`。 |
| INV-QA-11 | 通過 | `SLM` 3 案（V2→V3 合法升級含歷史負數前後數量回填、`payment_deadline_at` 與 `actor_id` 回填；帳不平或超 10M 整份回滾停於 V2）、`IMN` 9 案（正常 0 筆異常；獨立用完即丟資料庫注入改 `stock`、`HELD` 不符與斷鏈流水均精準檢出、記 `ERROR` 且不自動修改資料，上限記錄 100 筆）。（故意破壞情境使用獨立用完即丟資料庫，不適用「每案結束核對 0 列」。） |
| INV-QA-12 | 通過 | `SAT.cannotRemoveReservedStock`、`SAT.refusedFirstAdjustmentDoesNotCreateTheSku`、`AST.inactiveAndArchivedAreAdjustableButSellerMismatchIsAnInternalError`、`AST.originalMovementIsReplayedAndOnlyChangesAreAudited`＋實機驗證：正負調帳僅變動 `availableQty`、忽略多餘 `sellerId`/`availableQty` 欄位、不足回 `409 INSUFFICIENT_STOCK` 附調帳前現值；停售 SKU 與下架／封存商品皆可調帳；不存在 SKU 回 `404`。 |
| INV-QA-13 | 通過 | `SAT.duplicatedAdjustmentAppliesOnce`、`SWR.replayReturnsTheFirstResultIgnoringWhoAsksAndSurroundingSpace`、`SWR.oneKeyUsedForTwoSkusAtOnceTakesEffectOnce`（40 併發跨 SKU：1 APPLIED、19 ALREADY_APPLIED、20 ID_REUSED，落敗 SKU 不留空列）、`AST.originalMovementIsReplayedAndOnlyChangesAreAudited`＋實機驗證：`SUPER_ADMIN` 以同鍵＋空白包覆 `reason` 重送 `OPS_ADMIN` 的調帳回傳完全相同原結果；同鍵不同 `delta` 10 執行緒併發恰好 1 筆 `200`、9 筆 `409 IDEMPOTENCY_KEY_CONFLICT`。 |
| INV-QA-14 | 通過 | `SWR.deltaOutOfRangeIsRejected`、`SWR.reasonIsCountedInCharactersAfterStripping`、`SWR.totalStockStopsAtTheLimit`（含 `INTEGER` 極值相加防溢位）、`AST.validationPrecedesLookupAndDoesNotAudit`（4/5/500/501 emoji Unicode 字元、控制字元與無審計）、`AST.limitIncludesReservationsAndRejectedKeyRemainsFree`＋實機驗證：單交易測試 SQL 寫入 `stock=9,999,998` 與相符 `ADJUST` 流水後，API `+2` 達 `10,000,000` 成功、`+1` 回 `409 STOCK_LIMIT_EXCEEDED`（`details.totalQty=10000000, details.limit=10000000`）。 |
| INV-QA-15 | 通過 | `SWR.restockOverTheLimitChangesNothing`、`ICC.restockOverTheLimitFailsAtOnceAndSucceedsWhenReplayedLater`＋實機驗證：單交易建立 `COMMITTED`（5 件）並將 `available_qty` 置 `9,999,998`（含相符流水），投遞 `mercato.inventory.cancel_restock`（`event_id=3fcb8367-197e-43b8-9b5d-69a24fadfc1c`）即轉 `FAILED`（`restocking would exceed the stock limit`）；`OPS_ADMIN` 呼叫 `replay` 回 `403`；`OPS_ADMIN` 調降 `-10` 後由 `SUPER_ADMIN` 呼叫 `replay` 回 `200`，收斂為 `PUBLISHED`、`CANCELLED_RESTOCKED` 且最終 `available_qty=9,999,993`。「另一個 `checkoutId` 分區不受阻塞」由自動化測試 `OutboxInboxIntegrationTest.sameTopicPartitionKeyOrderingIsPreservedWithoutBlockingUnrelatedPartitions`、`sixFailuresTransitionToFailedEmitAlertBlockPartitionAndReplayUnblocksChain` 與 `nonRetryableExceptionFailsFastOnFirstAttemptRollsBackIsolatesTopicsAndAllowsReplay` 涵蓋。 |
| INV-QA-16 | 通過（當期模組範圍） | 獨立實機驗證（`qainv` 與 `qainv16` 補測）＋`AST.inactiveAndArchivedAreAdjustableButSellerMismatchIsAnInternalError`：於既有 `HELD` 預留存在時，分別呼叫 `catalog` 停售 SKU（`INACTIVE`）、商品下架（`INACTIVE`）與商品封存（`ARCHIVED`）皆回 `200` 不受阻擋；三種狀態變更後，既有 `HELD` 皆順利完成 `commit` → `COMMITTED` → `cancelRestock` → `CANCELLED_RESTOCKED` 與 `release` → `RELEASED`（補測 6 筆預留 `chk_qa16_deact_c`/`r`、`chk_qa16_unpub_c`/`r`、`chk_qa16_arch_c`/`r` 最終庫存皆回復 `10/0`，帳實核對 0 列異常），且停售／下架／封存後仍可後台調帳回 `200`。已停售／下架 SKU 禁止新結帳預留（`409 ITEM_UNAVAILABLE`）待 `ordering` 補驗。 |
| INV-QA-17 | 通過 | `AST.platformPermissionsAreIndependentAndCheckedBeforeInput`、`AST.auditInsertFailureRollsBackStockAndMovement`、`AST.deniedAuditFailureCountsOnceAndPreservesTheStockRefusal`＋實機驗證：IAM `V4__add_inventory_stock_read_permission.sql` 重複執行冪等；`database` 授權模式下匿名／無效 Token 回 `401 UNAUTHENTICATED`、買家與僅讀角色調帳回 `403 FORBIDDEN`、停權員工回 `403 ACCOUNT_NOT_ACTIVE`；`STOCK_ADJUST` 審計保留 `before_state`/`after_state`（`availableQty`/`reservedQty`）。 |
| INV-QA-18 | 通過 | `MAT` 14 案全綠（無跨 Schema 違規、無循環依賴、Spring Modulith 驗證通過）、`ICC` 18 案（重複／亂序／中斷／4 Relay 併發／壞訊息直接 `FAILED`／`REJECTED` 與 `NOT_FOUND` 不阻塞後續指令）、`AST`＋實機驗證：所有錯誤回 `application/problem+json` 附 `code`、`correlationId`、`Cache-Control: no-store`，符合 `401 → 403 → 400 → 404 → 409` 優先序。 |
| INV-QA-19 | 指標、告警、日誌與個別 trace 查詢通過；跨事件 Trace 串聯為已知缺口，待補上後重驗 | **第 1 階段**：`IMT` 4 案、`IMN` 9 案、`IMW.inventoryMetricsAreOnTheApplicationRegistry`（其中 `outcome="rejected"` 於實機值為 0，由自動化測試 `ICC.commitAfterReleaseIsReportedAndDoesNotHoldBackLaterCommands` 與 `IMT.nothingIsCountedUntilTheCallersTransactionCommits` 涵蓋）。<br>**第 2 階段（LGTM 實測）**：確認 `/actuator/prometheus` 未暴露（回 `401`），改查 LGTM PromQL 取得全部 9 組庫存指標；7 條 Grafana 告警規則全數實測觸發與恢復並收到 14 封 Mailpit 通知；Loki 查得庫存與 Outbox 日誌且無敏感資訊外洩；Tempo 依日誌 `trace_id` 查得兩條各自獨立之 trace。**已知缺口**：事件處理目前尚未接上原請求的 Trace（已排在 OR4 前補上），跨事件 Trace 串聯待補上後重驗（詳見第三節）。 |
| INV-QA-20 | 未到階段 | P1 後台管理 SPA（`INV-UI-A01`～`A04`）、P0b k6 壓測、P1/P2 安全庫存提醒、多倉、賣家自助調帳與流水帳時間分區歸檔，待後續階段交付時驗收。 |

---

## 三、`INV-QA-19` 第 2 階段實測證據（LGTM PromQL／Grafana 告警／Loki／Tempo）

執行時間：2027-01-02 02:56–03:14 UTC（專案 `qainv`，採樣率 `MANAGEMENT_TRACING_SAMPLING_PROBABILITY=1.0`）。

### 1. LGTM PromQL 指標快照（不開 `/actuator/prometheus`）

主庫實測階段於 `02:57:24Z` 透過 LGTM Prometheus API（`job="mercato-core"`，低基數標籤無 `skuId`/`checkoutId`/`actorId`）查得全部 9 組指標：

| 指標名稱 | 標籤與實測值（主庫階段） | 備註 |
| --- | --- | --- |
| `mercato_inventory_adjustments_total` | `{direction="in",size="large"}=1`、`{direction="in",size="normal"}=34`、`{direction="out",size="normal"}=1`、`{direction="out",size="large"}=0` | 交易提交後遞增、冪等重送不計 |
| `mercato_inventory_command_rejected_total` | `{outcome="not_found"}=1`、`{outcome="rejected"}=0` | 啟動時歸零註冊；`outcome="rejected"` 由 `InventoryCommandConsumerTest.commitAfterReleaseIsReportedAndDoesNotHoldBackLaterCommands` 驗證遞增 |
| `mercato_outbox_failed_total` | `{topic="mercato.inventory.commands.v1"}=2` | 涵蓋取消回補超限 `FAILED` |
| `mercato_inventory_overdue_held_reservations` | `1` | 單交易植入逾期 6 分鐘 `HELD`（含明細、`reserved_qty`、`RESERVE` 流水） |
| `mercato_inventory_oldest_overdue_held_seconds` | `370.82` | 超過 300 秒門檻；釋放後歸零 |
| `mercato_inventory_lock_timeouts_total` | `operation="adjust"/"reserve"/"command"` 皆為 `0` | 啟動時歸零註冊 |
| `mercato_inventory_orphan_scan_total` | 5 種 `result` 標籤皆為 `0` | 啟動時歸零註冊（B6 預設關閉） |
| `mercato_inventory_reconcile_mismatched_skus` | 主庫 `0`；獨立用完即丟庫 `qainv_broken` 改壞後為 `1`、修復後回 `0` | 兩句帳實核對 SQL 於主庫皆為 `0` 列 |
| `mercato_inventory_reconcile_last_success_epoch_seconds` | `1798858419` | 啟動後首次核對成功即更新 |

### 2. Grafana 7 條庫存告警規則觸發與恢復（`Mercato Inventory`）

以下 7 條規則均於 Grafana Alerting API 實測驗證 `firing` → `inactive` 狀態轉換，並於 Mailpit（`inventory@example.invalid`）收到對應 7 對共 14 封 `[FIRING:1]` 與 `[RESOLVED]` 郵件：

| 告警規則 | 嚴重度 | 觸發時間（UTC） | 恢復時間（UTC） | 驗證方式與門檻備註 |
| --- | --- | --- | --- | --- |
| `Inventory large-adjustment` | warning | `02:57:44Z` | `03:02:44Z` | API 調帳 `+1000` 觸發，5 分鐘視窗自然過期恢復 |
| `Inventory adjustment-frequency` | warning | `02:57:44Z` | `03:02:44Z` | 5 分鐘內 21 筆調帳觸發，5 分鐘視窗自然過期恢復 |
| `Inventory command-rejected` | warning | `02:57:44Z` | `03:02:44Z` | 投遞不存在 `checkoutId` 之 `commit_reservation`（`NOT_FOUND`）觸發，5 分鐘視窗過期恢復 |
| `Inventory command-failed` | critical | `02:57:24Z` | `03:02:44Z` | 投遞超 10M 上限之 `cancel_restock` 轉 `FAILED` 觸發，5 分鐘視窗過期恢復 |
| `Inventory overdue-held` | warning | `03:02:44Z` | `03:03:44Z` | 單交易植入逾期 >300s 之 `HELD` 預留（同步寫明細、`reserved_qty`、`RESERVE` 流水，主庫帳實 0 異常），**真實等待 `for: 5m`** 後觸發；投遞 `release_reservation` 後恢復 |
| `Inventory reconcile-mismatch` | critical | `03:05:48Z` | `03:06:48Z` | 於**獨立用完即丟資料庫 `qainv_broken`** 故意將 `stock.available_qty` 改為 `99`（流水為 `10`），指標升為 `1` 觸發；修復後指標歸 `0` 恢復，測畢 `DROP DATABASE qainv_broken` |
| `Inventory reconcile-stale` | critical | `03:13:40Z` | `03:14:31Z` | **正式門檻為 26 小時（`93,600` 秒）**；於隔離環境副本暫調門檻為 `30` 秒（保留 `for: 5m`），啟動完成一次核對後不再排程，逾 30 秒並持續 5 分鐘後觸發；改為每 15 秒核對後恢復，並立即還原正式設定（未修改 repo 檔案） |

### 3. Loki 日誌與 Tempo 追蹤關聯

- **Loki 索引標籤**：`/loki/api/v1/labels` 僅回傳 `["service_instance_id", "service_name"]`，無商品、SKU、帳號或結帳等高基數索引標籤。
- **日誌內容與去敏**：`{service_name="mercato-core"}` 查得 31 筆日誌，含庫存調帳、Outbox `FAILED`（`correlation_id=qa-over-fba95f7c`）、指令拒絕與 `SUPER_ADMIN` 重送（`correlation_id=qa-replay-84007dc5`）。以測試密碼、DB 密碼與合成信箱於全串流搜尋均為 **0 命中**。
- **Tempo 追蹤實查與已知缺口**：由 Loki 日誌 structured metadata 取得 `trace_id` 實查 Tempo `/api/traces/{traceId}`，取得兩條各自獨立之 trace：
  - `SUPER_ADMIN` 重送 HTTP 請求（`correlation_id=qa-replay-84007dc5`）：`trace_id=4639357ad3d5be57f2d9ffa58c6614c8` → HTTP `200`，回傳 `7` 個 span。
  - Outbox Relay `FAILED` 排程事件（`correlation_id=qa-over-fba95f7c`）：`trace_id=369bd8e88e2521fde41ea349523f7c6d` → HTTP `200`，回傳 `1` 個 span。
  - **已知缺口**：事件處理目前尚未接上原請求的 Trace（已排在 OR4 前補上），故本輪僅驗證個別 trace 查詢，**跨事件 Trace 串聯待補上後重驗**。

---

## 四、資源清理確認

驗收結束後已停止全部自建應用程序、刪除獨立用完即丟資料庫 `qainv_broken`，並執行 `docker compose down -v --remove-orphans` 移除 `qainv`（5 個容器、3 個資料卷、`qainv_default` 網路）與 `INV-QA-16` 補測之 `qainv16`（3 個容器、1 個資料卷、`qainv16_default` 網路）。核對結果：
- `docker ps -a --filter "name=qainv"`、`docker volume ls --filter "name=qainv"`、`docker network ls --filter "name=qainv"` 皆為空。
- 原有 `mercato-*` 容器未受任何影響，亦未占用連接埠 `8080`，且未修改任何產品程式碼。
