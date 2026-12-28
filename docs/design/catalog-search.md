# 商品與搜尋模組設計說明（P0a 第 5 項）

> **依據**：[`mercato.md`](../mercato.md) v1.5 第六、七、十一節。兩者不一致時以 `mercato.md` 為準。
> **範圍**：`catalog` 與 `search` 的模組 API、買家查詢 API、範例資料。後台的商品管理 API 屬第 11 項。

## 一、整體流程

```
catalog 指令 ──同一交易──> 商品資料 + Outbox 事件 ──Relay──> search 索引 ──> 搜尋 API
     └──────────────────────> 商品詳情 API（直接讀 catalog，下架立即生效）
```

`search` 只依賴 `catalog.api`，不讀 `mercato_catalog` 的資料表。`search` 模組的測試資料庫根本沒有這個 Schema，讀了就會失敗。

## 二、catalog

Schema 為 `mercato_catalog`，migration 為 `V2__create_categories_products_and_skus.sql`。

| 資料表 | 內容 |
| ----- | ----- |
| `category` | 分類樹；`path` 存從根到自己的所有分類 ID |
| `product` | 名稱、描述、分類、狀態、`version`、最近一次上架時間 `listed_at` |
| `sku` | 規格名稱、`seller_id`、狀態、價格（分）、`currency`、`price_version` |

* **ID 由呼叫端提供**，重複時拒絕。
* **金額**：必須是大於 0 的 `TWD`，且為 100 的倍數；程式與資料庫 CHECK 都會擋。
* **商品狀態**：草稿 → 上架，上架與下架可互轉，其他轉換拒絕。規格只有上架與下架，新規格預設上架。
* **買家看得到的條件**：商品與規格都是上架。沒有上架規格的商品視同下架。
* **版本**：每次異動先鎖住商品列。內容真的改變時，`product.version` 加一並寫一筆事件；改成相同的值不加版本，也不寫事件。`price_version` 只在該規格的價格改變時加一。
* **分類建立後不能改上層**，因此商品事件可以直接帶完整的分類路徑。日後若要搬移分類，必須同時更新底下所有商品的事件與索引。
* 同一筆交易要異動多個商品時，呼叫端須依商品 ID 排序，避免死鎖。

購物車與結帳使用 `findSkus`，一次取得多個規格的目前價格、`price_version`、名稱，以及是否可購買。

### 商品事件

| 欄位 | 值 |
| ----- | ----- |
| topic／partition key | `mercato.catalog.events.v1`／商品 ID |
| `eventType` | `mercato.product.changed`，所有異動共用 |
| `aggregateVersion` | `product.version` |
| `data` | 該版本的完整商品與全部規格（`ProductSnapshot`） |

事件帶完整內容而不是差異，因此漏看舊版本、重複或亂序都不影響結果：只要套用版本最大的那筆。

## 三、search

Schema 為 `mercato_search`，只有一張表 `product_index`，每個商品一列。名稱、規格與價格只包含上架的規格。

### 1. 關鍵字

商品與關鍵字用同一套規則處理（`SearchText`）：

1. Unicode NFKC 正規化並轉小寫，所以全形與半形、大小寫視為相同。不轉換繁簡。
2. 字母與數字以外的符號都視為空白，`%`、`_` 等沒有特殊意義。
3. 每個詞拆成**單字**與**相鄰兩字**，存入 `tokens`，用 GIN 索引查詢。

| 關鍵字 | 查詢方式 |
| ----- | ----- |
| 兩個字，例如「耳機」 | 直接比對 `耳機` |
| 一個字，例如「鍋」 | 直接比對 `鍋` |
| 三個字以上，例如「無線耳機」 | 先用 `無線`、`線耳`、`耳機` 縮小範圍，再確認原文真的包含整個詞 |
| 英數混合，例如 `X15手` | 與中文相同；可以比對詞的一部分，所以 `1000xm5` 找得到 `WH-1000XM5` |
| 多個詞 | 以空白分開，全部符合；可以分別出現在名稱與規格 |
| 只有符號或 emoji | 沒有結果 |

已知限制：

* 英文也是比對部分文字，`air` 會找到 `chair`。
* 符號會把詞分開，因此 `WH1000XM5` 找不到 `WH-1000XM5`。

不用 `pg_trgm`，因為它需要至少三個字才能有效使用索引。

### 2. 條件、排序與分頁

* **分類**：索引存完整的分類路徑，查上層分類就會包含所有子分類。
* **價格**：任一上架規格的價格在區間內（含上下限）即符合。
* **相關度**：名稱完全相同 → 名稱包含全部詞 → 需要靠規格名稱才符合。同級以最新上架優先。沒有關鍵字時等同最新上架。
* **價格排序**：用上架規格的最低價。所有排序最後都以商品 ID 由小到大決定先後。
* **游標**：記錄上一頁最後一筆的位置，並綁定查詢條件與排序；換了條件或內容被改過都會回 `400`。翻頁期間資料有變動時，沒有變動的商品仍不會重複。

### 3. 索引更新

* Inbox 擋掉重複的事件；`version` 比較擋掉較舊的事件。
* **事件本身不合規格**時，消費者拋出 `NonRetryableEventException`，直接轉 `FAILED`，不重試。包含內容不是合法格式（含 JSON `null`）、不支援的 `schemaVersion`、缺少必填欄位、欄位超過 `catalog` 允許的長度，以及內容的商品 ID 或版本與事件不符。修正後可重送。同一商品的後續事件會等待，其他商品不受影響。
* 寫入索引時的錯誤（例如資料庫中斷）照常重試。較舊的版本不是錯誤，事件正常完成。
* `mercato.catalog.events.v1` 上其他類型的事件與索引無關，直接略過。
* 草稿與下架的商品也留在索引表並標為不可見，才能保住版本，避免遲到的舊事件讓下架商品重新出現。

### 4. 重建

`SearchModuleApi.rebuildIndex()`，或以 `MERCATO_SEARCH_REBUILD_ON_STARTUP=true` 啟動一次。目前沒有後台 API。

* 透過 `catalog.api` 每次讀 500 個商品，每批一筆交易：先刪除這個範圍的索引，**再**讀一次商品，然後寫入。查詢只會看到整批的舊資料或新資料。
* 刪除後才讀商品，是因為已套用到索引的事件，在 `catalog` 一定更早提交，所以讀到的不會比索引舊。同時到達的事件會等這批完成，再以版本比較。
* 會修正錯誤的內容、補上缺少的商品，並刪除 `catalog` 沒有的商品。中斷後重新執行即可。
* 修改 `SearchText` 的規則後必須重建。

### 5. 查詢計畫

有兩個刻意的設計，避免 PostgreSQL 選到很慢的計畫：

* **每次都依實際條件規劃**（`plan_cache_mode = force_custom_plan`）。同一句 SQL 重複執行後，PostgreSQL 可能改用不看條件值的共用計畫。
* **有關鍵字時，先找出符合的商品再排序**（`OFFSET 0`）。否則 PostgreSQL 可能沿著排序索引逐筆找，若符合的商品都排在最後，就等於掃過全表。實測 0.5% 的「耳機」依最新上架排序時，確實選了這種計畫，花 34 ms；改成先查關鍵字後是 2 ms。

## 四、索引實測

環境：Windows 11 的 Docker Desktop、`postgres:16-alpine` 預設設定、333,334 個商品（1,000,002 個規格）。以 `EXPLAIN (ANALYZE, BUFFERS)` 執行程式實際使用的 SQL，每種只跑一次，僅供判斷是否使用索引，不是 P0b 的效能數據。

| 關鍵字 | 符合商品 | 使用的索引 | 相關度排序 | 其他排序 |
| ----- | ----- | ----- | ----- | ----- |
| 耳機（兩字） | 1,667 | GIN | 9.5 ms | 1.4–2.0 ms |
| 鍋（單字） | 334 | GIN | 0.7 ms | 0.4 ms |
| 無線耳機 | 103 | GIN | 0.6 ms | 0.5–0.6 ms |
| 耳機 nova（中英混合） | 176 | GIN | 1.2 ms | 0.8–1.0 ms |
| zz-1234（英數，沒有結果） | 0 | GIN | 0.4 ms | 0.2–0.3 ms |
| 耳機＋分類＋價格 | 最多 151 | GIN | 1.1 ms | 0.6–0.9 ms |
| 喇叭（常見詞） | 11,080 | GIN | 45 ms | 10–11 ms |
| 黑色（每個商品都有） | 333,334 | 全表掃描 | 310 ms | 275–288 ms |
| 只有分類 | 約 1,700 | 排序索引 | – | 4–25 ms |
| 沒有條件 | 333,334 | 排序索引 | – | 0.1 ms |

「耳機」的執行計畫：

```
Limit  (cost=5003.26..5003.31 rows=21 width=77) (actual time=1.990..1.992 rows=21 loops=1)
  Buffers: shared hit=1656
  ->  Sort  (cost=5003.26..5007.12 rows=1544 width=77) (actual time=1.989..1.990 rows=21 loops=1)
        Sort Key: product_index.listed_at DESC, product_index.product_id COLLATE "C"
        Sort Method: top-N heapsort  Memory: 29kB
        Buffers: shared hit=1656
        ->  Bitmap Heap Scan on product_index  (cost=33.42..4961.63 rows=1544 width=77) (actual time=0.338..1.800 rows=1667 loops=1)
              Recheck Cond: ((tokens @> '{耳機}'::text[]) AND visible)
              Heap Blocks: exact=1651
              Buffers: shared hit=1656
              ->  Bitmap Index Scan on idx_product_index_tokens_category  (cost=0.00..33.03 rows=1544 width=0) (actual time=0.233..0.234 rows=1667 loops=1)
                    Index Cond: (tokens @> '{耳機}'::text[])
                    Buffers: shared hit=5
Planning:
  Buffers: shared hit=1
Planning Time: 0.138 ms
Execution Time: 2.026 ms
```

* 幾乎所有商品都符合的詞會掃描全表，因為要替每筆計算相關度並排序。這個資料量約 0.3 秒，已接近 P0b「p95 低於 300 ms」的目標，需在 P0b 與 OpenSearch 比較時一併評估。
* CI 以 50,000 個商品執行 `SearchPlanTest`，確認選擇性高的關鍵字在每種排序都使用 GIN 索引。

重現方式：

```bash
./mvnw -B test -pl modules/search -am -Dtest=SearchPlanTest -Dsurefire.failIfNoSpecifiedTests=false -Dmercato.search.plan-products=333334
```

## 五、買家 API

都不需登入，`HEAD` 與 `GET` 相同，`OPTIONS` 不開放。錯誤為 `application/problem+json`，附 `type`、`code`、`correlationId` 與 `details`，由 `iam` 的全域例外處理統一產生：`catalog` 以 `iam.api.ResourceNotFoundException` 表示找不到商品，`search` 不自行處理例外。進不到全域例外處理的錯誤也是同一格式：請求內容讀取失敗等由 `iam` 的 `ProblemErrorController` 回應；Tomcat 直接拒絕的請求（例如路徑含 `%zz`、網址過長）由 `app` 的 `ProblemReportValve` 回應。

P0a 沒有上傳功能，因此以 `spring.servlet.multipart.enabled=false` 關閉 multipart 解析。開啟時，任何人對任何 `GET` 路徑送出損壞的 multipart 內容，都會讓 Tomcat 的解析器丟出種類不定的執行期例外而回 500，無法逐一辨認。關閉後，`GET` 會忽略這類內容，只收 JSON 的 API 回 `415`。日後要做上傳時，須重新處理這個問題。`PUT`、`PATCH`、`DELETE` 的 form 內容也以 `spring.mvc.formcontent.filter.enabled=false` 關閉解析，因為它在驗證身分之前執行，遇到損壞內容就失敗。

| 路徑 | 說明 |
| ----- | ----- |
| `GET /api/v1/search/products` | 搜尋，參數見下表 |
| `GET /api/v1/products/{productId}` | 商品與上架的規格；草稿、下架、不存在一律回相同的 `404 NOT_FOUND` |
| `GET /api/v1/products/categories` | 全部分類，上層排在子分類之前 |

| 搜尋參數 | 說明 |
| ----- | ----- |
| `keyword` | 最多 100 個字元；空白視為沒有條件 |
| `categoryId` | 不存在的分類回空清單 |
| `minPriceMinor`、`maxPriceMinor` | 以分為單位，包含上下限 |
| `sort` | `RELEVANCE`（預設）、`PRICE_ASC`、`PRICE_DESC`、`NEWEST` |
| `size` | 1 至 100，預設 20 |
| `cursor` | 上一頁回傳的 `nextCursor`；最後一頁為 `null` |

輸入不合法時回 `400 INVALID_REQUEST`，不會自動修正；包含無法解碼的參數，例如 `keyword=%zz`。

回應與 `X-Correlation-Id` 標頭的 `correlationId` 由 `iam` 的請求入口決定；商品事件從日誌 MDC 的 `correlation_id` 取得同一個值，沒有時自動產生。

## 六、範例資料

以 `MERCATO_SAMPLE_DATA_ENABLED=true` 啟動才會載入，預設關閉，不在 migration 內。內容為 `sample-data/catalog.json`：三層分類、15 個商品，包含多規格、三種商品狀態與下架的規格。它透過模組 API 建立，所以會經由事件進入索引；已存在的商品會略過。

## 七、驗收對照

| v1.5 第 5 項 | 測試 |
| ----- | ----- |
| 多規格、`seller_id`、價格大於 0、真的改變才加版本 | `CatalogServiceTest`：含 100 輪併發改價 |
| 狀態轉換、單一規格下架、規格異動讓 `aggregateVersion` 加一 | `CatalogServiceTest`：9 種轉換、每種異動各一筆事件 |
| 下架後詳情立即生效 | `CatalogSearchIntegrationTest`（HTTP） |
| 組合關鍵字、分類、價格 | `ProductSearchTest`：7 種關鍵字 × 6 種分類 × 4 種價格 × 4 種排序，共 672 種，結果與順序都與獨立實作相同 |
| 單字、兩字詞、不分大小寫、全部符合 | `ProductSearchTest`、`SearchTextTest`、`SearchPlanTest` |
| 相關度順序、最近一次上架時間 | `ProductSearchTest`、`CatalogServiceTest` |
| 游標分頁、超過 100 筆回 `400` | `ProductSearchTest`：500 筆同值資料；`CatalogSearchIntegrationTest` |
| 錯誤格式、無法解碼的參數回 `400` | `CatalogSearchIntegrationTest`；後台端點見 `IamSecurityAndAuditIntegrationTest` |
| 事件重複、亂序 | `ProductIndexerTest`：4 個版本的 24 種順序，各送兩次 |
| 更新中斷、`FAILED` 後重送 | `CatalogSearchIntegrationTest` |
| 不合規格的事件直接轉 `FAILED`，暫時性錯誤仍重試 | `ProductIndexerFailureTest`：33 種不合規格的事件、資料庫錯誤、舊版本、其他類型 |
| 重建期間可查詢，完成後一致 | `IndexRebuildTest`；`CatalogSearchIntegrationTest`：重建時持續改價與上下架 |

`CatalogSearchIntegrationTest` 每個案例結束後，都比對搜尋結果與 `catalog` 全部上架商品的內容，並比對兩邊所有商品的版本。

## 八、延後項目

| 項目 | 等待 |
| ----- | ----- |
| 後台商品管理 API、操作者與審計紀錄、觸發重建的 API | 第 4、11 項 |
| 百萬筆壓測、與 OpenSearch 比較 | P0b |
