# 商品目錄與搜尋後端獨立驗收

2026-12-31 UTC，QA Mary，基準 `632170d86457e9da7fdca802478e9616db40c45f`。[計畫](../../catalog/qa-test-plan.md)｜[RTM](../../catalog/qa-rtm.md)｜[main CI](https://github.com/joe830507/mercato-platform/actions/runs/52943254487)｜[後端實跑紀錄](https://github.com/joe830507/mercato-platform/actions/runs/52943254487/job/163914623862)

**當期後端 20 案通過、1 案失敗，另 3 案未到階段。** CAT-QA-23 的事件追蹤與 Loki 各有缺陷，詳見[告警與缺陷](alerts.md)。通過僅指本次後端範圍，不代表完整需求簽收。

## 證據與範圍

先比對 CI head、測試方法、斷言與 job 日誌。以下方法名均對應上述後端 job 的 Surefire 類別，日誌逐類計數，未列每個方法的時間。catalog 84、search 139、app 360、outbox 30、架構 14，均零失敗、錯誤或跳過。另核對 Grafana 查詢步驟執行 `test_catalog.py`。CI 的測試替身只證明各自邊界。下列真機數據來自獨立環境。

依[本機說明](../../../mercato-infra/local/README.md)複製 Compose 設定，專案 qae05、同名新庫與專用卷。PostgreSQL 18.7、Redis 7、Keycloak 26.8.4、LGTM 0.44.0、Mailpit。主機僅 loopback，API 18888，圖片驗證副本 18889，PG 15432，Keycloak 18180，Grafana 13000。JDK 25、Maven wrapper 離線 `-pl app -am -DskipTests package`，exec jar 使用 database 授權與專用 OTLP、issuer、JWK、Redis、DB。僅測試 realm 副本允許合成帳號直接登入，驗證實際簽章及 DB 權限。全程使用合成資料。時間與端點見 [HTTP 摘錄](http.csv)，路徑前綴為 /api/v1/，outbox 表示有無同 correlationId 事件。省略授權內容與請求本文。

下表縮寫 P、S、C、Q、Y 依序指 AdminProductIntegrationTest、AdminSkuIntegrationTest、AdminCategoryIntegrationTest、CatalogSearchIntegrationTest、CatalogSyncIntegrationTest。W、D、F 指 CatalogWriteRulesTest、CatalogServiceTest、CatalogRulesTest。B、R 指 BrandCategoryStockSearchTest、ProductSearchTest。

| CAT-QA | 當期結果 | CI 方法與實測，時間均 UTC |
|---|---|---|
| 01 | 通過 | P.createReadAndUpdateAreAudited、D.productHasSeveralSkusWithSellerPriceAndPriceVersion。零 SKU 草稿送其他 sellerId 仍為 sel_self_operated。單 SKU 空規格回空字串，多屬性按輸入順序以空格、斜線、空格連接。201 聚合含圖、分類、描述、品牌、狀態、SKU 價與貨號，SKU 無 version。 |
| 02 | 通過 | W.skusOfAProductShareAttributeNamesAndDifferInValues、W.skuCodesAreUniquePerSellerIgnoringCase、S.skuConflictsNameTheFieldAtFault。實測 100 含停售再加 1 及建立 101 均 400，原版 2 不變。0／5 組接受、6 拒絕。貨號 1／64 接受，空、65、空格、驚嘆號拒絕。兩空規格及交換順序加大小寫空白重複均 409，停售後仍檢查維度。 |
| 03 | 通過 | D.statusChanges、W.publishingNeedsAnImageWhichAListedProductKeeps、S.theLastActiveSkuOfAListedProductStays。草稿下架、無圖、無可售、最後停售各得對應 409。先下架能停售、啟用、重上架；三起始狀態皆可封存。OpenAPI 與 controller 只有分類可 DELETE。 |
| 04 | 通過 | W.archivedProductsOnlyMoveToAnotherCategory。10:07:58 對 987d50x 封存 v10 送 publish、unpublish、archive、改名、SKU 新增、PUT、price、activate、deactivate、改名兼換分類，10 筆皆 409 INVALID_STATUS_TRANSITION、DENIED、零事件。只換至 alt 得 v11、SUCCESS、1 事件，PDP 404。完全相同基本資料另見 200 無改版，依冪等規則處理。 |
| 05 | 通過 | D.onlyTwdUpToTheLimitIsAccepted、D.priceVersionIncreasesOnlyWhenThePriceReallyChanges。100、10000000000 分接受，同上限重送維持 v7。0、−100、101、10000000100、USD 拒絕。見下方改價鏈。畫面、舊訂單、新結帳未到階段。 |
| 06 | 通過 | W.categoriesAreNotLeavesOrEmptyForever、C.createRenameAndDeleteAreAuditedAndPublished、D.categoriesFormATreeListedParentsFirst。root→mid→leaf 及淺葉 alt，第四層 400。根與同父新增／更名撞正規化名稱 409。有子拒刪，草稿、下架、封存均阻刪，封存移類後 204。互斥見 07。 |
| 07 | 通過 | W.sameCodesInOppositeOrderDoNotDeadlock。四種掛載順序及反序實測見下方鎖表、http.csv。 |
| 08 | 通過 | F.unacceptableImageUrlsAreRejected、F.imageUrlsHaveAtMost2048Characters。HTTP 0／1／10 張接受、11 張或非空零／雙主圖拒絕，架上清空 409。HTTPS 預設／443、2048 接受，2049 拒絕。另送 http、javascript、data、帳密、444、IPv4／6、混合進位與整數位址、metadata IP、localhost 及子域、local、internal、尾點、空白、反斜線、控制字元皆 400。圖片副本指定隔離 DNS 與 443 監聽，控制查詢與連線留下 3 筆，10:16:38 再以 dynamic／static.qaimage.example.com 建兩筆含 SKU 圖的商品，URL 原樣，紀錄仍 3 筆。DOM、回退與破圖未到階段。 |
| 09 | 通過 | Q.hiddenProductsLookExactlyLikeMissingOnes、Q.productDetailShowsBrandImagesAndAttributesButNoSkuCode、InventoryAvailabilityIntegrationTest.limitsTheNumberOfDistinctSkus。10:15 停售 100 分低價後僅 300 分，缺列及可售量零皆 false，改為 1 即 true。重複 ID 合併、未知 false，只回 ID 與布林。恢復低價後最低 100。庫存隔離時實得 503，見告警。畫面未到階段。 |
| 10 | 通過 | B.relevanceRanksTitleThenBrandAndCategoryThenSkuValues、B.brandMustMatchAsAWholeAndKeepsSymbols、R.priceRangeIncludesItsBoundsAndNeedsOneSkuInside、R.matchesAnIndependentImplementation。測／測試／測試臺及混合祖先、葉、品牌、規格、大小寫命中，簡體、描述、停售值、未知分類不命中。負價與反向 400，SKU 再啟用 listedAt 不變。無品牌清單路由，點擊與元分轉換未到階段。 |
| 11 | 通過 | Q.malformedPercentEncodingIsAClientError、R.specialCharactersAreNeverWildcardsOrErrors。正式 SQL 與 HTTP 見下方搜尋。 |
| 12 | 通過 | R.pagesThroughHundredsOfTiesExactlyOnce、R.anyChangeToACursorIsDetected。四排序各 125／125 相等，詳見逐頁資料。 |
| 13 | 通過 | D.rolledBackChangeLeavesNoEvent、Q.crashesAroundTheIndexUpdateLoseNothing、ProductIndexerTest.lateEventDoesNotBringADelistedProductBack、EventContractTest.oldProductEventsGetDefaultsForTheNewFields／oldEventWithoutSkusHasNoSeller。舊版反序列化取第一 SKU 賣家或空、無品牌與圖片、由 specName 補屬性、skuId 補貨號。真實同步見下，購物車與結帳未到階段。 |
| 14 | 通過 | B.lateCategoryEventsNeverBringADeletedCategoryBack、B.productEventsThatArriveBeforeTheirCategoryAreFoundOnceItArrives、B.renamingACategoryChangesWhatItsProductsAreFoundBy、Q.searchKeepsAnsweringDuringARebuild。另實測中斷、並行與重跑。只部署本版，無舊讀者或公開重建路由。 |
| 15 | 通過 | W.retiringTheLastTwoSkusAtOnce。兩方向及雙停售見鎖表。 |
| 16 | 通過 | P.statusChangesAreAuditedAndCountedAfterTheyCommit、S.everyCommandIsAuditedWithTheSkuAndItsProduct。逐寫入缺版 400、舊版 409，含跨 SKU 競價與無異動重送。衝突提示與保留輸入未到階段。 |
| 17 | 通過 | CatalogMigrationTest.v3StopsOnOldDataAndLeavesEverythingAsItWas、W.theDatabaseItselfRefusesAForeignSellerAndARepeatedSpec、F.specKeyMatchesTheDocumentedValues。新增測試與實存向量見下。 |
| 18 | 通過 | C.aChangeThatCannotBeAuditedIsRolledBack、P.refusalsAreAuditedAndInvalidRequestsAreNot、S.everyCommandIsAuditedWithTheSkuAndItsProduct。見下方權限與審計。 |
| 19 | 通過 | ModuleArchitectureTest.crossModuleAccessIsRestrictedToApiPackageOnly／springModulithDiscoversAllDomainModulesAndVerifiesCleanly。pg_constraint 跨模組 FK 0，模組 View 0。目錄、搜尋與庫存 SQL 分離，重建走公開 API。HTTP 摘錄的 400／401／403／404／409／503 驗 application/problem+json、status、code、correlationId。購物車、訂單未到階段，日誌匯出另見 23。 |
| 20 | 通過 | P.eachEndpointNeedsItsPermission、S.writingAndPublishingAreSeparatePermissions、C.onlyStaffWithThePermissionMayWrite、P.theListFiltersAndPages。見權限矩陣，頁面入口未到階段。 |
| 21 | 未到階段 | Nuxt、CDN／ISR、HTML 60 秒、Webhook、載入回源與結帳未交付。 |
| 22 | 未到階段 | P0b 百萬 SKU、OpenSearch、中文分詞、容錯及效能門檻待驗。 |
| 23 | 失敗 | [兩項缺陷、告警與重送](alerts.md)。Kafka 消費端接續追蹤未到階段。 |
| 24 | 未到階段 | P1／P2 多分類、標籤、媒體、排序、賣家隔離與審核、促銷及歷史成交待驗。 |

## 權限與審計

10:07:56–58。用只有 read、write、publish、category:write 的四個 staff 帳號，另用匿名、無效憑證、buyer、DISABLED staff。對清單、單品、新建商品、新建分類、基本資料 PUT、SKU 新增／PUT／改價／停用／啟用、商品上架／下架／封存，各排除有權限的一人，13 × 7 = 91 筆全拒絕。匿名及無效各 13 筆 401，停權 13 筆 ACCOUNT_NOT_ACTIVE，其餘 52 筆 FORBIDDEN。有權限者可完成各操作，分類另以單權限改名、刪除。資料庫兩個管理角色各有四點，依本版 OpenAPI 記錄。匿名與 buyer 皆可查分類、搜尋、PDP、availability。四態以祖先 ID 加大寫完整貨號查得各一筆，含停售規格，截短貨號零筆。

[http.csv](http.csv) 依 correlationId 在庫外核對 HTTP、audit_logs 和 outbox_events。10:17 對帳 1006 筆成功目錄審計與 1006 筆事件，集合差異 0，排除另一次重送。actor_id、actor_realm、created_at（UTC）、resource_id、correlation_id 缺值 0。SKU 以 resource_id 記 SKU、metadata.productId 記商品。下架、封存缺值、全空白、trim 後 4／501 字均 400，兩方向 5／500 字含非 BMP 成功，SQL length 分別 5／500。成功建立含 SKU 僅一筆審計，版本與狀態拒絕為 DENIED＋metadata.code，輸入 400 無成功寫入。

## 鎖與提交

10:06:47–49。第三條 PG 連線 BEGIN 後對目標列 FOR UPDATE，兩個 HTTP 工作執行緒依序進入，從 pg_stat_activity 的 wait_event、pg_blocking_pids 確認兩者都在等，才釋放屏障。下表由左至右為屏障 PID、先排隊 PID、後排隊 PID。先排隊者等 transactionid，後者等 tuple；反序貨號兩者皆等 transactionid。回應和審計順序見 [HTTP](http.csv)。

| 交易順序 | PID | 提交後結果 |
|---|---|---|
| 掛載 → 增子 | 382 / 130 / 131 | 201 → 409 CATEGORY_HAS_PRODUCTS |
| 增子 → 掛載 | 389 / 130 / 131 | 201 → 409 CATEGORY_NOT_LEAF |
| 掛載 → 刪除 | 396 / 131 / 130 | 201 → 409 CATEGORY_HAS_PRODUCTS |
| 刪除 → 掛載 | 403 / 131 / 130 | 204 → 400 INVALID_REQUEST |
| 同時 AB、BA | 410 / 130 / 131 | AB 201，BA 409 SKU_CODE_EXISTS。僅 b033aab，b033aA／B 的 position 1／2，無死鎖 |
| 上架 → 停售 | 431 / 130 / 131 | ACTIVE v2 留 1，舊版 409 currentVersion 2，重試 LAST_ACTIVE_SKU |
| 停售 → 上架 | 445 / 130 / 131 | DRAFT v2 留 0，舊版 409 currentVersion 2，重試 NO_ACTIVE_SKU |
| 架上最後兩 SKU 競停 | 459 / 130 / 131 | ACTIVE v3 留 1，第二筆 409 currentVersion 3，重試 LAST_ACTIVE_SKU |
| 跨 SKU 同版改價 | 473 / 131 / 130 | v2 只提交一次，第二筆 409 currentVersion 2，同值新版本 200 無事件或成功審計 |

## 搜尋

10:10:13 與 10:14:23–24。keyword、brand、categoryId 分別送 %00、%01、%zz 均 400 INVALID_REQUEST。商品 title、brand、description、categoryId 寫入 NUL 拒絕。將百分號、底線、反斜線、兩種引號、句點、😀 分別作為純符號與 needle〈符號〉end，共 14 筆商品及同名品牌。各純符號搜尋為空，混排均回同 7 筆，品牌精確各 1 筆，100% 與 100 相同且非空。[PG auto_explain](plans.txt) 開啟 analyze、buffers，保留綁定與實際計畫。needle%25end 品牌索引 1 列、3 個 buffer hit，分詞索引 7 列、17 hit。

以 [125 筆種子](seeds.csv) 的序號 i 設上架時間為 10:06:00 加 i mod 9 微秒，價格為 10000 + 100 × (i mod 4) 分，seed0 已改為 3000。凍結後用 keyword=seed、brand=QA、root 分類及閉區間 3000–10300，size=13。[逐頁結果](pages.csv) 用序號對應完整 ID，游標僅留摘要。Python 獨立依最低價升／降，或同分時微秒降序，最後依 ID 升序。四組各 10 頁，逐項相等、重複及缺漏各 0，尾頁 null。預設 20、1、100 合法，0、−1、101、損壞、竄改與改關鍵字／分類／品牌／上下限／排序皆 400。

## 事件與重建

10:06:02 Relay 暫停，seed0 v3 的 PDP 已是 3000 分，搜尋空。恢復後以商品 prd_01a2cb9625617000b2e106dcfc2d7c0d 量測，從送出寫入到 PDP 即時重讀及每 25 ms 輪詢搜尋命中正確價、標題或消失，含 HTTP 時間。上架、改名、改價、下架、再上架、封存分別 250、546、469、531、532、484 ms。v4 改價 10000 → 200 分，priceVersion 2，10:12:25.426100 審計，.429 HTTP 返回，.863774 Inbox 處理，事件與 DB 皆 200 分。最後 v7 visible=false。追蹤缺口見 [23](alerts.md)。

10:13:54–10:14:03。以單次 MERCATO_SEARCH_REBUILD_ON_STARTUP=true、停用該副本 Relay，線上實例持續處理異動。在隔離索引以測試 trigger 令 seed0 等 6 秒、seed509 拋錯。期間新增 concurrent、刪除 toDelete、改價及下架 rebuildQA，45 次查詢皆 100 筆。第二批失敗後第一批 500 列 xmin=5164，新增未刪、刪除有墓碑，商品 v4 不可見。移除 trigger 重跑，xmin 5186／5187 分別 500／98。從兩 schema 分開匯出 ID、版本、可見性、分類及路徑，598 對 598 差集空。停止重建副本。最終 605 對 605，174 可見，分類墓碑 6，1006 筆 PUBLISHED 與 1006 筆 processed_events。

## Migration

正式 Flyway V3，catalog V3__extend_categories_products_and_skus.sql checksum 412987367，search V3__add_brand_stock_and_category_index.sql −2040017715。CI 已驗分類非空與空庫，新增 [CatalogMigrationTest](../../../mercato-core/modules/catalog/src/test/java/io/github/joe830507/mercato/catalog/internal/CatalogMigrationTest.java) 的 v3PreservesLegacyProductsAndSkusWhenUpgradeIsRefused，以 `-pl modules/catalog -am -Dtest=CatalogMigrationTest#v3PreservesLegacyProductsAndSkusWhenUpgradeIsRefused -Dsurefire.failIfNoSpecifiedTests=false test` 實跑 1、跳過 0。合法 1／1／1 舊列遇重設提示，三表 JSON 前後一致，歷史僅 V1、V2。

HTTP 寫入後查 sku.spec_key，與獨立 Python trim、NFKC、小寫、NFKC、空白收斂、依名稱碼點排序及 UTF-8 SHA-256 相符。空規格為 `e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`。尺寸 L、顏色黑與交換順序含全形 ｌ 皆序列化為 `2:尺寸1:l2:顏色1:黑`，得 `47348feb4770060eaf09fee86978fe0971fdc59a9e4bbd2025f3c97e88708a1b`。五組含全形空白、冒號、非 BMP 的 `1:a3:b c3:a:11:x1:尺1:😀1:黑1:z1:😀3:a:b` 得 `93661ce9d0134311f4db623a3e9367c0c2894379a9eae6e4a0baa7f2ddad827c`。

## 清理

10:23 核對 13 對觸發／解除通知後停止自建程序，移除 qae05 專用容器、網路及三個卷。依名稱篩選容器（含已停止）、卷與網路皆空。未使用主機 8080，未操作既有服務。
