# Catalog & Search 細部資料庫設計與 ERD

> **狀態**：草案，待 Tech Lead 審查。
> **依據**：[Catalog & Search 系統設計](../design/catalog-search.md)（以下簡稱「設計」）、[ADR-0011](../adr/ADR-0011-product-aggregate-boundary.md)、[ADR-0004](../adr/ADR-0004-transactional-outbox-and-event-publisher-abstraction.md)、[Catalog PRD & SRS](prd-srs.md)、[`mercato.md`](../mercato.md)。內容不一致時以設計與 ADR 為準，沒寫清楚的列在[第七節](#七待確認)。
> **範圍**：PostgreSQL 16 的 `mercato_catalog` 與 `mercato_search`，只含 P0a。本文不是 migration，欄位與約束由後續的 V3 起實作。`mercato_outbox`、`mercato_iam`、庫存的表不在此重述。

## 一、閱讀方式

### 1.1 標記

| 標記 | 意思 |
| ----- | ----- |
| **現況** | 已由 `catalog` [V1](../../mercato-core/modules/catalog/src/main/resources/db/migration/catalog/V1__init_schema.sql)、[V2](../../mercato-core/modules/catalog/src/main/resources/db/migration/catalog/V2__create_categories_products_and_skus.sql) 或 `search` [V1](../../mercato-core/modules/search/src/main/resources/db/migration/search/V1__init_schema.sql)、[V2](../../mercato-core/modules/search/src/main/resources/db/migration/search/V2__create_product_index.sql) 建立，不改 |
| **新增** | 設計已定，V3 建立 |
| **變更** | 既有欄位或約束，V3 調整 |
| **建議** | 設計沒有寫、本文提出的補強，採用與否見 [Q1](#七待確認)。拿掉也不影響其他內容 |

### 1.2 資料表總覽

| 資料表 | 狀態 | 用途 | 會不會刪除資料 |
| ----- | ----- | ----- | ----- |
| [`mercato_catalog.category`](#31-category變更) | 變更 | 3 層分類樹 | 會，限沒有子分類也沒有商品 |
| [`mercato_catalog.product`](#32-product變更) | 變更 | SPU，聚合根 | 不刪，封存 |
| [`mercato_catalog.sku`](#33-sku變更) | 變更 | SKU，規格、售價與貨號 | 不刪，停售 |
| [`mercato_catalog.product_image`](#34-product_image新增) | 新增 | 商品圖片，最多 10 張 | 更新圖片時整組取代 |
| [`mercato_search.product_index`](#35-product_index變更) | 變更 | 商品搜尋讀模型 | 可整張重建 |
| [`mercato_search.category_index`](#36-category_index新增) | 新增 | 用分類名稱搜尋 | 不刪，留墓碑 |

品牌只是 `product.brand` 一個欄位，**沒有品牌主檔**。owner 已決定設計的 B1：P0 只做「點品牌名稱看同品牌商品」，不提供品牌清單 API，所以也不為「列出所有品牌」建表或索引。

### 1.3 共同規則

* **識別碼**：`VARCHAR(64) COLLATE "C"`，由後端產生（`prd_`、`sku_`、`cat_` 加 UUIDv7），資料庫不設預設值。`COLLATE "C"` 讓依 ID 排序不受主機語系影響。
* **時間**：`TIMESTAMPTZ`，沒有預設值，由應用層的 `Clock` 傳入 UTC，並先截到**微秒**（現況的 `CatalogService.now()`），與 PostgreSQL 的精度一致。
* **金額**：`BIGINT`，單位是分。
* **版本**：`product.version`、`category.version`、`sku.price_version` 都從 1 開始。
* **長度**：`VARCHAR(n)` 以字元（code point）計算，與設計相同；Java 的 `String.length()` 算的是 UTF-16 單位，檢查時要改用 `codePointCount`。
* **外鍵**：只在 `mercato_catalog` 內建立，不設 `CASCADE`。跨 Schema 沒有外鍵；`mercato_search` 內也沒有，因為事件可能先後不一。
* **命名**：沿用 `pk_`、`fk_`、`uq_`、`chk_`、`idx_`。`uq_` 的名稱同時是程式判斷錯誤碼的依據（見 [5.7](#57-唯一約束與錯誤碼)），改名要一起改程式。

## 二、ERD

### 2.1 `mercato_catalog`

```mermaid
erDiagram
    category |o--o{ category : "上層"
    category ||--o{ product : "掛載，限葉節點"
    product ||--o{ sku : "規格，最多 100"
    product ||--o{ product_image : "圖片，最多 10"

    category {
        varchar_64 category_id PK
        varchar_64 parent_id FK "可空，根層"
        varchar_100 name
        text name_key "新增，正規化名稱"
        text_array path "根到自己，1 至 3 層"
        bigint version "新增"
        timestamptz created_at
        timestamptz updated_at "新增"
    }
    product {
        varchar_64 product_id PK
        varchar_64 seller_id "新增，建立後不變"
        varchar_64 category_id FK
        varchar_200 title
        text description
        varchar_100 brand "新增，可空"
        varchar_16 status "變更，加 ARCHIVED"
        bigint version "整個聚合的樂觀鎖"
        timestamptz listed_at "可空，最近上架"
        timestamptz created_at
        timestamptz updated_at
    }
    sku {
        varchar_64 sku_id PK
        varchar_64 product_id FK
        varchar_64 seller_id FK "SPU 的副本"
        integer position
        varchar_64 sku_code "新增，貨號"
        jsonb attributes "新增，0 至 5 組"
        varchar_64 spec_key "新增，SHA-256"
        varchar_2048 image_url "新增，可空"
        varchar_16 status
        bigint price_minor "單位是分"
        varchar_3 currency
        bigint price_version
        timestamptz created_at
        timestamptz updated_at
    }
    product_image {
        varchar_64 product_id PK, FK "新增表"
        integer position PK "1 至 10"
        varchar_2048 url
        boolean is_primary
    }
```

`sku` 以複合外鍵 `(product_id, seller_id)` 參照 `product`，圖上只畫成一條關聯。

### 2.2 `mercato_search`

```mermaid
erDiagram
    product_index {
        varchar_64 product_id PK
        bigint version "product.version"
        boolean visible
        varchar_200 title
        varchar_100 brand "新增，可空"
        text brand_key "新增，可空"
        varchar_2048 primary_image_url "新增，可空"
        varchar_64 category_id
        text_array category_path
        varchar_3 currency "可空"
        bigint min_price_minor "可空"
        bigint max_price_minor "可空"
        bigint_array sku_prices
        text_array active_sku_ids "新增"
        timestamptz listed_at "可空"
        text title_text
        text base_text "新增，名稱與品牌"
        text search_text "名稱、品牌、規格值"
        text_array tokens
    }
    category_index {
        varchar_64 category_id PK "新增表"
        bigint version "category.version"
        varchar_100 name
        text name_text
        boolean deleted "墓碑"
    }
```

## 三、資料表

### 3.1 `category`（變更）

| 欄位 | 型別 | `NOT NULL` | 狀態 | 說明 |
| ----- | ----- | :-----: | ----- | ----- |
| `category_id` | `VARCHAR(64) COLLATE "C"` | ✓ | 現況 | 刪除後不可重複使用，否則會被搜尋的墓碑擋住 |
| `parent_id` | `VARCHAR(64) COLLATE "C"` | | 現況 | 根層為空。建立後不變，**沒有搬移分類的功能** |
| `name` | `VARCHAR(100)` | ✓ | 現況 | 顯示用原文 |
| `name_key` | `TEXT` | ✓ | 新增 | 正規化名稱，由程式算出。用 `TEXT` 是因為 NFKC 可能讓文字變長 |
| `path` | `TEXT[]` | ✓ | 現況 | 從根到自己的 ID。不能搬移，所以只在建立時寫一次 |
| `version` | `BIGINT` | ✓ | 新增 | 建立為 1，更名加 1。刪除事件帶「目前版本加 1」 |
| `created_at` | `TIMESTAMPTZ` | ✓ | 現況 | |
| `updated_at` | `TIMESTAMPTZ` | ✓ | 新增 | |

| 約束 | 狀態 | 內容 | 擋下什麼 |
| ----- | ----- | ----- | ----- |
| `pk_category` | 現況 | `(category_id)` | 重複 ID |
| `fk_category_parent` | 現況 | `parent_id` → `category` | 上層不存在；刪除還有子分類的分類 |
| `chk_category_path` | 現況 | `path[cardinality(path)] = category_id` | 路徑結尾不是自己 |
| `uq_category_parent_name` | 新增 | `UNIQUE NULLS NOT DISTINCT (parent_id, name_key)` | 同層同名，**包含根層**（一般的唯一約束不會比對 `NULL`） |
| `chk_category_depth` | 新增 | `cardinality(path) BETWEEN 1 AND 3` | 第 4 層。也補上現況的漏洞：空陣列會讓 `chk_category_path` 算出 `NULL` 而通過 |
| `chk_category_version` | 新增 | `version >= 1` | |
| `chk_category_path_parent` | 建議 | `path[cardinality(path) - 1] IS NOT DISTINCT FROM parent_id` | 路徑與上層不符，例如用錯誤的路徑繞過層數限制 |

「商品只掛葉節點」要看其他列，CHECK 做不到，由程式加鎖保證，見 [5.4](#54-掛商品新增子分類與刪除分類)。

### 3.2 `product`（變更）

| 欄位 | 型別 | `NOT NULL` | 狀態 | 說明 |
| ----- | ----- | :-----: | ----- | ----- |
| `product_id` | `VARCHAR(64) COLLATE "C"` | ✓ | 現況 | |
| `seller_id` | `VARCHAR(64) COLLATE "C"` | ✓ | 新增 | P0 由 `mercato.catalog.default-seller-id` 填入，建立後不可改 |
| `category_id` | `VARCHAR(64) COLLATE "C"` | ✓ | 現況 | |
| `title` | `VARCHAR(200)` | ✓ | 現況 | |
| `description` | `TEXT` | ✓ | 現況 | 可為空字串，上限 10,000 字由程式檢查 |
| `brand` | `VARCHAR(100)` | | 新增 | 顯示用原文，空白存為 `NULL` |
| `status` | `VARCHAR(16)` | ✓ | 變更 | 加入 `ARCHIVED` |
| `version` | `BIGINT` | ✓ | 現況 | 商品、任何 SKU 或圖片異動一次就加 1，也是事件的 `aggregateVersion`。寫入時比對 `expectedVersion` 是**新增** |
| `listed_at` | `TIMESTAMPTZ` | | 現況 | 每次上架都更新 |
| `created_at`、`updated_at` | `TIMESTAMPTZ` | ✓ | 現況 | |

| 約束 | 狀態 | 內容 | 擋下什麼 |
| ----- | ----- | ----- | ----- |
| `pk_product` | 現況 | `(product_id)` | |
| `fk_product_category` | 現況 | `category_id` → `category` | 分類不存在；刪除還有商品的分類 |
| `chk_product_version` | 現況 | `version >= 1` | |
| `uq_product_id_seller` | 新增 | `UNIQUE (product_id, seller_id)` | 供 `sku` 的複合外鍵參照 |
| `chk_product_status` | 變更 | `DRAFT`、`ACTIVE`、`INACTIVE`、`ARCHIVED` | P2 的 `PENDING_REVIEW`、`SUSPENDED` 先不放 |
| `chk_product_listed_at` | 變更 | `status = 'ARCHIVED' OR (status = 'DRAFT') = (listed_at IS NULL)` | 草稿有上架時間；上架、下架中卻沒有。封存兩種都可以 |

* 已有 SKU 的商品，改 `seller_id` 會被 `sku` 的外鍵擋下。**沒有 SKU 的草稿擋不住**，要由程式保證：任何 `UPDATE` 都不寫這一欄。
* CHECK 只看得到最後的值。狀態轉換、封存後不可改，由程式鎖定商品後判斷。

### 3.3 `sku`（變更）

| 欄位 | 型別 | `NOT NULL` | 狀態 | 說明 |
| ----- | ----- | :-----: | ----- | ----- |
| `sku_id` | `VARCHAR(64) COLLATE "C"` | ✓ | 現況 | |
| `product_id` | `VARCHAR(64) COLLATE "C"` | ✓ | 現況 | |
| `seller_id` | `VARCHAR(64) COLLATE "C"` | ✓ | 變更 | 改為 SPU 的副本。現況沒有 `COLLATE "C"`，一併補上 |
| `position` | `INTEGER` | ✓ | 現況 | 顯示順序，從 1 開始遞增 |
| `sku_code` | `VARCHAR(64) COLLATE "C"` | ✓ | 新增 | 貨號，保留原本大小寫。`COLLATE "C"` 為建議：索引的 `lower()` 才不受主機語系影響（例如土耳其文的 `I`） |
| `attributes` | `JSONB` | ✓ | 新增 | 有順序的 `[{"name": "顏色", "value": "黑"}]`，存原文；沒有屬性是 `[]` |
| `spec_key` | `VARCHAR(64) COLLATE "C"` | ✓ | 新增 | 規格組合的 SHA-256，小寫十六進位 |
| `image_url` | `VARCHAR(2048)` | | 新增 | 選填的規格圖 |
| `status` | `VARCHAR(16)` | ✓ | 現況 | `ACTIVE`、`INACTIVE` |
| `price_minor` | `BIGINT` | ✓ | 現況 | |
| `currency` | `VARCHAR(3)` | ✓ | 現況 | 只有 `TWD` |
| `price_version` | `BIGINT` | ✓ | 現況 | 只在這個 SKU 改價時加 1，供結帳判斷變價，**不是樂觀鎖** |
| `created_at`、`updated_at` | `TIMESTAMPTZ` | ✓ | 現況 | |
| `spec_name` | `VARCHAR(200)` | ✓ | **移除** | `specName` 改由程式依 `attributes` 組出 |

SKU 沒有自己的 `version`，一律用 `product.version`（ADR-0011）。

| 約束 | 狀態 | 內容 | 擋下什麼 |
| ----- | ----- | ----- | ----- |
| `pk_sku` | 現況 | `(sku_id)` | |
| `uq_sku_position` | 現況 | `UNIQUE (product_id, position)` | 順序重複 |
| `chk_sku_status`、`chk_sku_price_version` | 現況 | `ACTIVE`／`INACTIVE`；`>= 1` | |
| `chk_sku_price`、`chk_sku_currency` | 現況 | `price_minor > 0`；`TWD` 且是 100 的倍數 | 零元、負數、非整數元 |
| `fk_sku_product_seller` | 變更 | `(product_id, seller_id)` → `product`，取代 `fk_sku_product` | SKU 與商品賣家不同 |
| `uq_sku_product_spec` | 新增 | `UNIQUE (product_id, spec_key)` | 同商品規格重複，含停售的；沒有屬性的 SKU 也因此最多一個 |
| `uq_sku_seller_code` | 新增 | 唯一索引 `(seller_id, lower(sku_code))` | 同賣家貨號重複，不分大小寫 |
| `chk_sku_attributes` | 新增 | 是 JSON 陣列且最多 5 個元素 | 寫法見下方 |
| `chk_sku_code` | 建議 | `sku_code ~ '^[A-Za-z0-9._-]{1,64}$'` | 格式不符的貨號 |
| `chk_sku_spec_key` | 建議 | `spec_key ~ '^[0-9a-f]{64}$'` | 誤存原文或大寫雜湊，造成重複規格沒被擋下 |
| `chk_sku_position` | 建議 | `position BETWEEN 1 AND 100` | SKU 不會刪除、`position` 只會遞增，所以這條等於由資料庫保證**每個商品最多 100 個 SKU** |
| `chk_sku_price_max` | 建議 | `price_minor <= 10000000000` | 超過 1 億元 |

```sql
-- jsonb_array_length 遇到非陣列會直接丟錯，而 AND 不保證由左到右計算，所以用 CASE。
CONSTRAINT chk_sku_attributes CHECK (
    CASE WHEN jsonb_typeof(attributes) = 'array'
         THEN jsonb_array_length(attributes) <= 5 ELSE false END)
```

* **`spec_key` 算法**見設計 [2.2](../design/catalog-search.md#22-欄位規則)。對照值供 Java 與 migration 共用，雜湊前以 UTF-8 編碼：

  | 屬性 | 雜湊前的文字 | `spec_key` |
  | ----- | ----- | ----- |
  | 沒有 | 空字串 | `e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855` |
  | 尺寸 L、顏色黑 | `2:尺寸1:l2:顏色1:黑` | `47348feb4770060eaf09fee86978fe0971fdc59a9e4bbd2025f3c97e88708a1b` |

* 屬性名稱一致、最後一個 `ACTIVE` SKU，資料庫表達不了，由程式鎖定商品後檢查，見 [5.3](#53-停售最後兩個-active-sku)。

### 3.4 `product_image`（新增）

| 欄位 | 型別 | `NOT NULL` | 說明 |
| ----- | ----- | :-----: | ----- |
| `product_id` | `VARCHAR(64) COLLATE "C"` | ✓ | |
| `position` | `INTEGER` | ✓ | 顯示順序 |
| `url` | `VARCHAR(2048)` | ✓ | 規則由程式檢查，見設計 [2.3](../design/catalog-search.md#23-圖片網址) |
| `is_primary` | `BOOLEAN` | ✓ | |

| 約束 | 內容 | 擋下什麼 |
| ----- | ----- | ----- |
| `pk_product_image` | `(product_id, position)` | 順序重複 |
| `fk_product_image_product` | `product_id` → `product` | |
| `chk_product_image_position` | `position BETWEEN 1 AND 10` | 第 11 張 |
| `uq_product_image_primary` | 部分唯一索引 `(product_id) WHERE is_primary` | 兩張主圖 |

* 更新圖片時在同一筆交易**先刪除該商品的全部圖片，再寫入**。逐列 `UPDATE` 互換主圖會中途撞到唯一索引。
* 「有圖片就必須剛好一張主圖」、「上架中必須有主圖」由程式檢查；資料庫只保證最多一張。

### 3.5 `product_index`（變更）

每個商品一列，**不可見的商品也留著**，用 `version` 擋下遲到的舊事件。

| 欄位 | 型別 | `NOT NULL` | 狀態 | 說明 |
| ----- | ----- | :-----: | ----- | ----- |
| `product_id` | `VARCHAR(64) COLLATE "C"` | ✓ | 現況 | |
| `version` | `BIGINT` | ✓ | 現況 | 等於 `product.version` |
| `visible` | `BOOLEAN` | ✓ | 現況 | 商品 `ACTIVE` 且至少一個 `ACTIVE` SKU |
| `title` | `VARCHAR(200)` | ✓ | 現況 | |
| `brand` | `VARCHAR(100)` | | 新增 | 顯示用 |
| `brand_key` | `TEXT` | | 新增 | 正規化品牌，保留符號，只供完整比對 |
| `primary_image_url` | `VARCHAR(2048)` | | 新增 | |
| `category_id` | `VARCHAR(64) COLLATE "C"` | ✓ | 變更 | 只補上 `COLLATE "C"` |
| `category_path` | `TEXT[]` | ✓ | 現況 | |
| `currency` | `VARCHAR(3)` | | 現況 | 以下三欄不可見時為空 |
| `min_price_minor`、`max_price_minor` | `BIGINT` | | 現況 | 可售 SKU 的最低、最高價 |
| `sku_prices` | `BIGINT[]` | ✓ | 現況 | 可售 SKU 的價格，去重 |
| `active_sku_ids` | `TEXT[]` | ✓ | 新增 | 可售 SKU，供查庫存；不可見時是空陣列 |
| `listed_at` | `TIMESTAMPTZ` | | 現況 | |
| `title_text` | `TEXT` | ✓ | 現況 | 名稱經 `SearchText` 處理 |
| `base_text` | `TEXT` | ✓ | 新增 | 名稱＋品牌，算相關度用 |
| `search_text` | `TEXT` | ✓ | 變更 | 內容加入品牌：名稱＋品牌＋可售 SKU 的規格值 |
| `tokens` | `TEXT[]` | ✓ | 變更 | `search_text` 的單字與相鄰兩字，內容隨之改變 |

| 約束 | 狀態 | 內容 |
| ----- | ----- | ----- |
| `pk_product_index` | 現況 | `(product_id)` |
| `chk_product_index_visible` | 現況 | 可見時，幣別、最低價、最高價、上架時間都不可為空 |
| `chk_product_index_version` | 建議 | `version >= 1` |
| `chk_product_index_brand` | 建議 | `(brand IS NULL) = (brand_key IS NULL)` |
| `chk_product_index_active_skus` | 建議 | `visible = (cardinality(active_sku_ids) > 0)` |

### 3.6 `category_index`（新增）

| 欄位 | 型別 | `NOT NULL` | 說明 |
| ----- | ----- | :-----: | ----- |
| `category_id` | `VARCHAR(64) COLLATE "C"` | ✓ | 主鍵 `pk_category_index` |
| `version` | `BIGINT` | ✓ | 等於 `category.version`。建議加 `chk_category_index_version`：`version >= 1` |
| `name` | `VARCHAR(100)` | ✓ | |
| `name_text` | `TEXT` | ✓ | 經 `SearchText` 處理 |
| `deleted` | `BOOLEAN` | ✓ | 墓碑。刪除後保留這一列，遲到的舊事件才不會讓分類復活 |

最多幾千列，直接掃描，除主鍵外不建索引。

## 四、查詢與索引

### 4.1 `mercato_catalog`

| 索引 | 狀態 | 服務的查詢 |
| ----- | ----- | ----- |
| `pk_product` | 現況 | 商品詳情、鎖定商品、重建時依 ID 分批 |
| `idx_product_created (created_at DESC, product_id)` | 新增 | 後台清單，沒有分類條件，或分類涵蓋大量商品 |
| `idx_product_category_created (category_id, created_at DESC, product_id)` | 新增，取代 `idx_product_category` | 後台清單依葉分類篩選；「分類底下有沒有商品」；刪除分類時的外鍵檢查 |
| `uq_category_parent_name` | 新增 | 「有沒有子分類」、同層同名檢查 |
| `pk_sku` | 現況 | 購物車、結帳批次查 SKU |
| `uq_sku_position` | 現況 | 讀取商品的全部 SKU 並依序排列、計算 `ACTIVE` 數量 |
| `uq_sku_seller_code` | 新增 | 貨號唯一；後台依貨號查詢 |
| `uq_sku_product_spec` | 新增 | 規格重複檢查 |
| `pk_product_image` | 新增 | 依序讀取圖片 |
| `uq_product_image_primary` | 新增 | 後台清單的主圖、上架檢查主圖 |

* **後台依貨號查詢**寫成 `seller_id = :sellerId AND lower(sku_code) = lower(:skuCode)`。P0 帶預設賣家。不帶賣家時要掃過整個索引，實測 10 萬筆約 1.9 ms，帶賣家則是 0.02 ms。
* **分類含子分類**：先從 `category` 找出 `path @> ARRAY[:categoryId]` 的 ID（只有幾百到幾千列，直接掃描），再以 `category_id = ANY(...)` 查商品。
* **只用狀態篩選**沒有專屬索引。資料很少的狀態會掃過多數商品，實測 10 萬筆中找 50 筆約 6 ms，P0 可接受，見 [Q7](#七待確認)。
* **讀取完整商品維持一句 SQL**〔現況的規定〕，版本、價格與圖片才會來自同一時間點。加入圖片時，要在子查詢先用 `jsonb_agg(... ORDER BY position)` 聚合，不可直接再 JOIN 一張表，否則 100 個 SKU × 10 張圖會變成 1,000 列。

### 4.2 `mercato_search`

全部是 `WHERE visible` 的部分索引，查詢必須帶 `visible` 才用得到。

| 索引 | 狀態 | 服務的查詢 |
| ----- | ----- | ----- |
| `idx_product_index_tokens_category`：GIN `(tokens, category_path)`，`fastupdate = off` | 現況 | 關鍵字、分類（含子分類）、分類名稱比對，單獨或合併使用 |
| `idx_product_index_newest (listed_at DESC, product_id)` | 現況 | `NEWEST`，沒有關鍵字 |
| `idx_product_index_price_asc (min_price_minor, product_id)` | 現況 | `PRICE_ASC` |
| `idx_product_index_price_desc (min_price_minor DESC, product_id)` | 現況 | `PRICE_DESC` |
| `idx_product_index_brand (brand_key, listed_at DESC, product_id)` | 新增 | 點品牌名稱看同品牌商品，預設最新在前。改用價格排序時，先取出該品牌再排序 |

* 查詢 SQL 見設計 [5.3](../design/catalog-search.md#53-一次搜尋)。有關鍵字時維持 `OFFSET 0` 與 `plan_cache_mode = force_custom_plan`〔現況〕。
* 關鍵字對應的分類：`SELECT category_id FROM mercato_search.category_index WHERE NOT deleted AND strpos(name_text, :term) > 0`。

### 4.3 游標分頁

每種排序最後都以商品 ID 由小到大決定，因此順序唯一。每頁取 `size + 1` 筆判斷有沒有下一頁。

| 清單 | 狀態 | 排序 | 游標內容 |
| ----- | ----- | ----- | ----- |
| 後台商品 | 新增 | `created_at DESC, product_id` | 時間、ID |
| `NEWEST` | 現況 | `listed_at DESC, product_id` | 時間、ID |
| `RELEVANCE` | 現況 | `rank DESC, listed_at DESC, product_id` | 等級、時間、ID |
| `PRICE_ASC`、`PRICE_DESC` | 現況 | `min_price_minor`（或 `DESC`）、`product_id` | 價格、ID |

```sql
-- 後台清單下一頁。時間由新到舊、ID 由小到大，方向不同，不能寫成 (created_at, product_id) < (...)。
WHERE created_at <= :cursorTime
  AND (created_at < :cursorTime OR product_id > :cursorProductId)
ORDER BY created_at DESC, product_id
LIMIT :sizePlusOne
```

* 第一個條件看似多餘，但有它才能從索引中間開始讀，不必從頭略過。
* **時間游標必須保留微秒**，沿用 `SearchCursor` 存「從 1970 年起的微秒數」。若捨去成毫秒，同一毫秒內還沒顯示的商品會被 `created_at <= :cursorTime` 排除而漏掉。`Instant.toEpochMilli()` 與 JavaScript 的 `Date` 都會捨去，所以游標對前端是不透明字串，不讓前端自行組時間。
* 游標要綁定篩選條件；換條件或被改過回 `400`。後台清單照搜尋的做法。
* 翻頁途中有人改價或重新上架，該商品會換位置，可能重複或略過；只保證資料沒有變動時不重複、不遺漏（`mercato.md` 的規定）。`created_at` 不會變，後台清單沒有這個問題。

## 五、交易與鎖

### 5.1 共同規則

* 隔離等級維持 `READ COMMITTED`：**每一句 SQL** 只看得到它開始時已提交的資料。因此檢查一律在**取得鎖之後，用另一句 SQL** 執行；寫在 `FOR UPDATE` 同一句，看到的可能是等待前的舊資料。
* **鎖順序固定**：分類 → 商品 → SKU、圖片 → 審計 → Outbox。一筆交易異動多個商品時，依商品 ID 排序。
* 同一筆交易寫入**業務資料、`version`、成功審計、Outbox 事件**，一起提交或一起回滾。交易期間不呼叫外部服務。
* `404`、`409` 先回滾業務交易，再用獨立交易寫 `DENIED` 審計。

| 操作 | 狀態 | 取得的鎖 | 同一筆交易的寫入 |
| ----- | ----- | ----- | ----- |
| 建立商品 | 變更 | 目標分類 `FOR SHARE` | `product`、`sku`、`product_image`、審計、商品事件 |
| 更新基本資料、改分類 | 變更 | 目標分類 `FOR SHARE` → 商品 `FOR UPDATE` | `product`、`product_image`、審計、商品事件 |
| 上架、下架、封存 | 變更 | 商品 `FOR UPDATE` | `product`、審計、商品事件 |
| 新增、修改、改價、停售、恢復 SKU | 變更 | 商品 `FOR UPDATE` | `sku`、`product`、審計、商品事件 |
| 新增子分類 | 變更 | 上層分類 `FOR UPDATE` | `category`、審計、分類事件 |
| 新增根分類 | 變更 | 不先取鎖，靠 `uq_category_parent_name` | 同上 |
| 更名、刪除分類 | 新增 | 該分類 `FOR UPDATE` | 同上 |

現況是只鎖商品，不鎖分類，也不比對版本、不寫審計、不發分類事件。

### 5.2 一次商品異動

```sql
BEGIN;
-- 1. 會改分類時才需要；查不到就是分類不存在，回 400
SELECT path FROM mercato_catalog.category WHERE category_id = :categoryId FOR SHARE;
-- 2. 鎖聚合根
SELECT status, version, category_id FROM mercato_catalog.product WHERE product_id = :productId FOR UPDATE;
-- 3. 比對 version = :expectedVersion，再用各自的 SQL 檢查業務規則
-- 4. 寫入 product、sku、product_image
UPDATE mercato_catalog.product SET version = version + 1, updated_at = :now WHERE product_id = :productId;
-- 5. 寫成功審計；讀出完整商品，寫 Outbox
COMMIT;
```

* 檢查順序見設計 [4.1](../design/catalog-search.md#41-鎖與檢查順序)。取得鎖之後才比對版本，兩個人同時送出相同的 `expectedVersion`，只有先取得鎖的成功，後到的看到新版本，回 `409 VERSION_CONFLICT`。
* 內容沒有變動就不加版本、不寫事件、不寫審計。
* 建立時 `version` 直接是 1，不執行加 1。

### 5.3 停售最後兩個 `ACTIVE` SKU

```sql
-- 已持有商品的 FOR UPDATE，且商品是 ACTIVE
SELECT count(*) FROM mercato_catalog.sku
WHERE product_id = :productId AND status = 'ACTIVE' AND sku_id <> :skuId;
-- 0 就回滾，回 409 LAST_ACTIVE_SKU；否則停售
```

| 做法 | 兩人同時停售最後兩個 SKU 的實測結果 |
| ----- | ----- |
| 先鎖商品，再用另一句計數（採用） | 一個成功，一個被拒，剩 1 個 |
| 不鎖商品，直接計數 | 兩個都成功，剩 0 個 |

* 透過 API 時，後到的一方通常先遇到 `VERSION_CONFLICT`，同樣不會違反規則。
* 上架時檢查「至少一個 `ACTIVE` SKU」與「有主圖」用同一把鎖，所以「上架」與「停售最後一個 SKU」、「移除主圖」同時發生也不會兩邊都通過。
* 商品不是 `ACTIVE` 時可以停售全部 SKU。
* 資料庫沒有第二道防線（ADR-0011 已放棄 trigger），因此**所有寫入都必須先鎖商品**，不可直接 `UPDATE sku`。

### 5.4 掛商品、新增子分類與刪除分類

`FOR SHARE` 與 `FOR UPDATE` 互斥，但 `FOR SHARE` 彼此不擋，多個商品可同時掛到同一分類。

| 先取得分類鎖 | 後到的一方取得鎖之後 |
| ----- | ----- |
| 掛商品 | 新增子分類、刪除：看到商品，回 `CATEGORY_HAS_PRODUCTS` |
| 新增子分類 | 掛商品：看到子分類，回 `CATEGORY_NOT_LEAF`；刪除：回 `CATEGORY_HAS_CHILDREN` |
| 刪除分類 | 掛商品、新增子分類：鎖不到任何列，回 `400`。程式漏檢查時，外鍵仍會擋下 |

```sql
-- 掛商品前
SELECT EXISTS (SELECT 1 FROM mercato_catalog.category WHERE parent_id = :categoryId);
-- 新增子分類、刪除前。任何狀態的商品都算，含封存
SELECT EXISTS (SELECT 1 FROM mercato_catalog.product WHERE category_id = :categoryId);
```

* **分類沒有搬移功能**，所以不會有「搬移後超過 3 層」或形成循環的競爭。新增子分類時，上層的 `path` 不會變，層數在鎖定後讀一次即可。
* **商品換分類**只鎖目標分類，不鎖原分類。商品離開的同時刪除原分類：刪除的一方在商品交易提交前還看得到商品而被拒，提交後才能刪除，不會留下指向不存在分類的商品。
* 分類沒有改變時不檢查葉節點，掛在非葉節點的既有商品仍可編輯。
* 兩人同時建立同名的同層分類，或同時建立同名根分類，由 `uq_category_parent_name` 擋下後到的一方。

### 5.5 一次寫入多個 SKU

依 `lower(sku_code)` 排序寫入，`position` 仍照請求順序。實測兩筆交易以相反順序寫入相同貨號時會死鎖；排序後，後到的一方只會得到唯一約束錯誤。

現況的 `insertSku` 在 SQL 內以 `MAX(position) + 1` 決定順序，排序寫入後會打亂顯示順序，要改為由程式傳入 `position`。

### 5.6 事件與索引更新

* **寫入事件**：[`OutboxWriter`](../../mercato-core/libs/outbox-core/src/main/java/io/github/joe830507/mercato/libs/outbox/OutboxWriter.java) 要求呼叫端已有交易〔現況〕，所以不會只有資料或只有事件。版本在聚合的鎖內產生，同一聚合的事件順序與版本順序一致。
* **事件識別**：商品是 `<商品 ID>:v<版本>:changed`，分類加上 `category:` 前綴，因為 `uq_outbox_idempotency` 是全域唯一。
* **消費**：Inbox 記錄與索引更新在同一筆交易。索引用 `INSERT ... ON CONFLICT DO UPDATE ... WHERE 現有 version < 新 version`，較舊或重複的事件更新 0 列。`category_index` 用同樣寫法；刪除事件只把 `deleted` 設為真。
* **重建分類表**：與商品重建共用 `pg_advisory_xact_lock`〔現況的 `lockRebuild`〕，避免兩個重建互相死鎖。接著鎖住 `category_index` 現有的列，**再**讀 `catalog`。寫入條件放寬為 `<=`；`catalog` 已沒有的列只設 `deleted`，不改 `version`，之後真正的刪除事件版本較大，仍會套用。

### 5.7 唯一約束與錯誤碼

鎖定後先查詢再寫入，才能依設計規定的順序回錯誤。但不同商品之間沒有共同的鎖，同時使用同一貨號只能靠唯一約束，所以仍要把約束名稱轉成錯誤碼：

| 約束 | 錯誤 | 正常情況下能否靠鎖避免 |
| ----- | ----- | ----- |
| `uq_sku_seller_code` | `409 SKU_CODE_EXISTS` | 不能，跨商品 |
| `uq_category_parent_name` | `409 CATEGORY_NAME_EXISTS` | 不能，更名只鎖自己；根層沒有上層可鎖 |
| `uq_sku_product_spec` | `409 SKU_SPEC_DUPLICATE` | 能，已鎖商品 |
| 其他 | `500` | 代表程式漏了檢查，應告警 |

唯一約束錯誤會讓整筆交易失效，必須先回滾，再以獨立交易寫 `DENIED` 審計。

## 六、由現況演進

V1、V2 不修改。順序與中止條件以設計[第九節](../design/catalog-search.md#九由現況演進)為準，以下是資料庫層要注意的地方。

| 步驟 | 內容 | 注意事項 |
| ----- | ----- | ----- |
| 1 | 執行中止檢查 | 任何一項不符就丟出例外，列出 ID，整個 migration 回滾 |
| 2 | `catalog` V3：新欄位先允許空值 → 回填 → 設 `NOT NULL` → 加約束與索引 | 先加 `uq_product_id_seller` 再換外鍵；最後才移除 `spec_name` |
| 3 | `search` V3：清空 `product_index`，加欄位與索引，建立 `category_index` | 清空後新欄位可直接 `NOT NULL` |
| 4 | 重建一次索引 | migration 不發事件，`category_index` 與新欄位都靠重建填入 |

| 欄位 | 回填方式 |
| ----- | ----- |
| `product.seller_id` | 該商品 SKU 共同的賣家 |
| `sku.sku_code` | `sku_id` |
| `sku.attributes` | `[{"name": "規格", "value": <spec_name>}]` |
| `sku.spec_key`、`category.name_key` | 與 Java 相同的正規化，見 [Q2](#七待確認) |
| `category.version` | 1 |
| `category.updated_at` | `created_at`（設計未寫，本文建議） |

採用 `chk_sku_price_max` 與 `chk_sku_position` 時，要把「價格超過 1 億元」與「超過 100 個 SKU」加入中止檢查。

### 驗證紀錄

2026-12-29 以 PostgreSQL 16.15 容器套用兩個模組現有的 V1、V2，再套用本文結構的草稿：

| 項目 | 結果 |
| ----- | ----- |
| 第 4 層、同層同名、根層同名、空路徑、路徑與上層不符、刪除有商品的分類 | 全部被拒絕 |
| SKU 賣家不同、貨號只差大小寫、規格重複、順序重複、第 101 個 SKU、貨號格式不符、超過 1 億元 | 全部被拒絕 |
| `attributes` 是物件、數字或 6 個元素 | 全部被 CHECK 拒絕，沒有型別錯誤 |
| 未知狀態、狀態與 `listed_at` 不符、第 11 張圖、兩張主圖 | 全部被拒絕 |
| 草稿直接封存（`listed_at` 為空）、先刪後寫更換主圖 | 成功 |
| 改商品賣家 | 有 SKU 時被拒絕；**沒有 SKU 時成功**，需由程式擋 |
| 100 個會因 NFKC 變長的相同字元作為分類名稱 | `name_key` 為 3,300 bytes，因 PostgreSQL 自動壓縮，仍可寫入索引 |
| 併發停售最後兩個 SKU，有鎖與無鎖 | 剩 1 個與 0 個 |
| 先掛商品再新增子分類、先新增子分類再掛商品 | 後到的一方等待，並看到先到者的資料 |
| 刪除分類後掛商品 | 鎖不到列；略過檢查直接寫入時被外鍵拒絕 |
| 相反順序與排序後寫入相同貨號 | 前者死鎖，後者只有唯一約束錯誤 |
| 10 萬個商品：後台清單翻頁、葉分類、根分類、貨號、「有沒有子分類」與「有沒有商品」、品牌、關鍵字加分類 | 都使用第四節的索引；關鍵字加分類是同一個 GIN 的 `BitmapOr` |

沒有驗證：正式 migration 與舊資料回填、Java 程式、Outbox 與審計的同交易寫入、上架與停售同時發生、分類表重建的併發、Java 與 SQL 的正規化是否一致，以及 P0b 規模的效能。由實作的整合測試涵蓋。

## 七、待確認

以下是來源沒寫清楚或互相矛盾的地方，本文沒有自行決定。

| # | 問題 | 影響 | 建議 |
| ----- | ----- | ----- | ----- |
| Q1 | 標為「建議」的補強是否採用：`chk_category_path_parent`、`chk_sku_code`、`chk_sku_spec_key`、`chk_sku_position`、`chk_sku_price_max`、`chk_product_index_*`（version、brand、active_skus）、`chk_category_index_version`，以及 `sku_code` 的 `COLLATE "C"` | 設計 3.1 把 100 個 SKU 上限列為「資料庫表達不了」，又說價格的既有約束不變；其中 `chk_sku_position` 與 `chk_sku_price_max` 與這兩句不同 | 全部採用，成本低，且能擋下繞過程式的寫入 |
| Q2 | 「正規化」的細節沒有定義：哪些字元算空白、轉小寫後是否再做一次 NFKC（現有 `SearchText` 會做兩次） | 直接決定 `spec_key`、`name_key`、`brand_key`。上線後才改，就要全部重算，還可能出現重複 | 定為：去前後空白 → NFKC → `toLowerCase(Locale.ROOT)` → 再一次 NFKC → 連續的 Unicode 空白收斂成一個半形空白 → 再去前後空白。回填用 Java 版的 Flyway migration，與程式共用同一個方法，避開資料庫語系差異 |
| Q3 | 模組 API 要不要帶 `expectedVersion`：設計 7.1 說所有異動都加入，4.3 的圖卻有「模組內部呼叫，沒有帶版本」 | 決定是否保留不比對版本的入口 | 一律必填，只留一個入口；`LAST_ACTIVE_SKU` 仍會在版本正確、只剩一個可售 SKU 時發生 |
| Q4 | 第 101 個 SKU 與第 4 層分類回 `400`，但要讀到目前狀態才能判斷；設計 4.1 把 `400` 排在 `404`、封存與版本檢查之前 | 舊畫面同時遇到版本過期與 SKU 已滿時，要回哪一個 | 只看請求就能判斷的 `400` 維持最先；需要目前狀態的 `400` 放在版本檢查之後，與業務規則一起判斷 |
| Q5 | 範例資料用固定的分類 ID。刪除後再次啟動，載入程式會以版本 1 重建同一個 ID，與設計 5.5「分類 ID 不可重複使用」衝突 | Outbox 的 `category:<ID>:v1:changed` 重複，啟動失敗；就算事件已清除，也會被墓碑擋住 | 只影響開發環境。範例資料只在 `category` 為空時載入分類，或文件註明要重設資料庫 |
| Q6 | P2 多賣家時，後台依貨號查詢要不要指定賣家 | 不同賣家可有相同貨號，不帶賣家會回多筆，也較慢 | P0 固定帶預設賣家；P2 再決定是否新增 `(lower(sku_code))` 索引 |
| Q7 | 後台清單只用狀態篩選，要不要加 `(status, created_at DESC, product_id)` | 只在該狀態的商品很少、總量很大時變慢 | P0 不加，P0b 壓測後再決定 |

已由 owner 決定、來源文件尚未更新：設計第十一節的 B1 仍標為待確認，實際已決定 P0 不提供品牌清單 API，需另行同步。
