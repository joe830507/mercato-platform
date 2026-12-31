# 商品目錄與搜尋（Catalog & Search）系統分析與設計

> **依據**：[Catalog PRD & SRS](../catalog/prd-srs.md)（以下簡稱 PRD）、[`mercato.md`](../mercato.md)；權限、審計與錯誤語意沿用 [IAM 設計](iam.md)。需求內容不在此重抄，只寫怎麼做。
> **架構取捨**：見 [ADR-0011](../adr/ADR-0011-product-aggregate-boundary.md)。與 PRD 不同之處見[第十一節](#十一需求差異與待確認)，PRD 更新前以本文件為準。
> **標示**：〔已實作〕是 main 上已有的行為；〔新增〕是本次設計、尚未寫程式。「實測」指 2026-12-29 以 PostgreSQL 16.15 容器驗證過 SQL 行為，不代表 Java 已完成；其餘標「待實測」。
> **版本更新**：本機 Compose 與 Testcontainers 已升級至 PostgreSQL 18.7。下列 16.15 實測紀錄保留原測試版本。

## 一、範圍、現況與差距

範圍是 PRD 的 P0a。不含 OpenAPI 與 migration SQL。**假設 P0 沒有正式環境**，因此 migration 一次到位，不做新舊欄位並存。程式路徑省略共同前綴 `mercato-core/modules/`。

| 項目 | 現況 | 差距 |
| ----- | ----- | ----- |
| 賣家 | `seller_id` 只在 `sku`（[`catalog` V2](../../mercato-core/modules/catalog/src/main/resources/db/migration/catalog/V2__create_categories_products_and_skus.sql)） | 歸屬商品，SKU 留受保護的副本 |
| 狀態 | 資料庫與 [`ProductStatus`](../../mercato-core/modules/catalog/src/main/java/io/github/joe830507/mercato/catalog/api/ProductStatus.java) 已是 `DRAFT`、`ACTIVE`、`INACTIVE` | 只缺終態 `ARCHIVED` |
| 上架門檻 | 沒有檢查；沒有 `ACTIVE` SKU 的商品只是不顯示 | 鎖定後計數，見 [4.3](#43-併發停售最後兩個-active-sku) |
| 樂觀鎖 | 有 `version`，但寫入不比對（[`CatalogService`](../../mercato-core/modules/catalog/src/main/java/io/github/joe830507/mercato/catalog/internal/CatalogService.java)） | 寫入都帶 `expectedVersion` |
| 商品欄位 | 名稱、描述、一個 `spec_name` | 品牌、圖片、規格屬性、貨號 |
| 分類 | 深度不限、任何分類都能掛商品、不能改名或刪除 | 最多 3 層、只掛葉節點、可改名與刪除 |
| 搜尋 | 比對名稱與規格（[`ProductIndexRepository`](../../mercato-core/modules/search/src/main/java/io/github/joe830507/mercato/search/internal/ProductIndexRepository.java)） | 加品牌、分類名稱、缺貨標示 |
| 庫存查詢 | [`InventoryModuleApi`](../../mercato-core/modules/inventory/src/main/java/io/github/joe830507/mercato/inventory/api/InventoryModuleApi.java) 只有單筆 `findStock`，沒有 HTTP API | 批次查詢與公開 API |
| 後台 API、審計 | 沒有 | 見[第六節](#六權限與-api)、[第八節](#八審計與可觀測性) |

### 元件圖

```mermaid
flowchart LR
    BUYER["買家、訪客"]
    OPS["平台營運"]
    subgraph CORE["mercato-core"]
        IAM["iam<br/>授權、審計"]
        CAT["catalog<br/>商品、分類"]
        SEA["search<br/>索引、分類表"]
        INV["inventory<br/>庫存"]
        CO["cart、ordering"]
        OB["outbox-core<br/>Outbox、Relay、Inbox"]
    end
    BUYER -- "商品詳情、分類" --> CAT
    BUYER -- "搜尋" --> SEA
    BUYER -- "詳情頁庫存" --> INV
    OPS -- "後台 API" --> CAT
    CAT -- "iam.api：權限、審計" --> IAM
    CAT -- "同交易寫事件" --> OB
    OB -. "商品、分類事件" .-> SEA
    SEA -- "catalog.api：重建" --> CAT
    SEA -- "inventory.api：批次查庫存" --> INV
    CO -- "catalog.api" --> CAT
    CO -- "inventory.api" --> INV
```

* 實線箭頭是編譯期相依的方向（買家與營運除外），虛線是事件投遞。`search → inventory` 是新增的相依；`inventory` 不依賴任何業務模組，所以不會形成循環。`arch-tests` 的 `noCyclesBetweenDomainModules` 會持續把關。
* 詳情、購物車、結帳一律讀 `catalog`，下架與改價立即生效；只有搜尋結果允許延遲，正常 5 秒內。

## 二、狀態與商品規則

### 2.1 狀態圖

```mermaid
stateDiagram-v2
    state "SPU（商品）" as SPU {
        [*] --> DRAFT : 建立
        DRAFT --> ACTIVE : publish
        ACTIVE --> INACTIVE : unpublish（必填原因）
        INACTIVE --> ACTIVE : publish
        DRAFT --> ARCHIVED : archive（必填原因）
        ACTIVE --> ARCHIVED : archive（必填原因）
        INACTIVE --> ARCHIVED : archive（必填原因）
        DRAFT --> PENDING_REVIEW : P2 送審
        PENDING_REVIEW --> ACTIVE : P2 核准
        PENDING_REVIEW --> DRAFT : P2 退回
        ACTIVE --> SUSPENDED : P2 強制下架
        INACTIVE --> SUSPENDED : P2 強制下架
        SUSPENDED --> INACTIVE : P2 解除
        SUSPENDED --> ARCHIVED : P2 封存
        ARCHIVED --> [*]
    }
```

```mermaid
stateDiagram-v2
    state "ACTIVE（可售）" as A
    state "INACTIVE（停售）" as I
    [*] --> A : 新增（預設）
    [*] --> I : 新增（暫不開售）
    A --> I : deactivate，商品上架中且這是最後一個可售 SKU 時拒絕
    I --> A : activate
```

* `PENDING_REVIEW`、`SUSPENDED` 只是 P2 規劃，P0 不進 CHECK 與 enum。
* **上架條件**：至少一個 `ACTIVE` SKU，否則 `NO_ACTIVE_SKU`；再檢查有主圖，否則 `PRIMARY_IMAGE_REQUIRED`。每次上架更新 `listed_at`；已上架時再送 `publish` 沒有變動，不更新。
* **沒有 `ACTIVE` SKU 就不顯示**的讀取規則保留〔已實作〕，用來保護既有資料。既有的這類商品不強制改狀態。
* **封存是終態**：之後內容、價格、SKU 的異動，以及再次封存，都回 `409 INVALID_STATUS_TRANSITION`。**唯一例外是改分類**，否則封存商品會讓那個分類永遠不能刪除或再分層。改分類照常帶 `expectedVersion`、加版本、寫事件與審計，新分類也必須是葉節點。
* 沒有刪除商品或 SKU 的 API。
* 上架中的商品不能把主圖拿掉，回 `409 PRIMARY_IMAGE_REQUIRED`，要先下架。既有商品原本就沒有圖片時，仍可修改其他欄位。

### 2.2 欄位規則

以下長度都以 Unicode 字元（code point）計算，先去除前後空白再檢查；不可含控制字元，描述可以有換行與 Tab。違反欄位規則回 `400`。

**正規化**只用於比對，畫面仍顯示原文。步驟固定為：去除前後空白 → NFKC → `toLowerCase(Locale.ROOT)` → 再一次 NFKC → 連續空白收斂成一個半形空白 → 再去除前後空白。空白一律指 Unicode `White_Space`，欄位檢查前的去除前後空白也用同一組。`spec_key`、`name_key`、`brand_key` 與品牌篩選共用**同一個方法**，不可各寫一份；上線後修改就要全部重算。

| 欄位 | 規則 |
| ----- | ----- |
| `title`、`description` | 1 至 200 字；0 至 10,000 字 |
| `brand` | 選填，最多 100 字，空白存為 `NULL`。沒有品牌主檔 |
| `sellerId` | 由設定 `mercato.catalog.default-seller-id` 填入（預設 `sel_self_operated`，與範例資料相同），請求不帶；建立後不可改 |
| `priceMinor`、`currency` | 單位是**分**，只收 `TWD`，須為 100 的倍數，100 至 10,000,000,000（1 元至 1 億元）。資料庫、事件、API 全部用分，換算成元只在畫面做 |
| `attributes` | 有順序的 `{name, value}`，0 至 5 組；名稱 1 至 30 字、值 1 至 100 字；同一 SKU 內正規化後的名稱不可重複 |
| `specName` | 不可輸入。由值依序以「` / `」組成，最長 512 字；沒有屬性時是空字串 |
| `skuCode`（貨號） | **必填**，`^[A-Za-z0-9._-]{1,64}$`，同一賣家內不分大小寫唯一，否則 `409 SKU_CODE_EXISTS` |
| `images` | 最多 10 張，順序即顯示順序；不是空清單時必須剛好一張 `primary`，否則 `400` |
| `imageUrl`（SKU） | 選填一張 |
| SKU 數量 | 每個商品最多 100 個，含停售的 |

**規格組合**

* 同一商品的所有 SKU（含停售的）必須使用**同一組屬性名稱**，順序可以不同，不符回 `409 SKU_SPEC_NAMES_MISMATCH`。只有一個 SKU 的商品可以自由改名稱；有兩個以上時不能增加、移除或改名維度，要另建商品。
* 屬性組合不可重複，否則 `409 SKU_SPEC_DUPLICATE`。沒有屬性的 SKU 因此最多一個，而且不能與有屬性的 SKU 並存。
* 建立商品時，同一份請求內的 SKU 彼此衝突，也回上面同一個 `409`，讓前端只需處理一種代碼。

**`spec_key` 的組成**：屬性依「正規化後的名稱」以 code point 排序，每組寫成 `<名稱長度>:<名稱><值長度>:<值>` 後相接，取 SHA-256 的十六進位（64 字元）。

* 例如尺寸 L、顏色黑，得到 `2:尺寸1:l2:顏色1:黑`。每段都帶長度，所以值裡有 `/`、`:` 或引號也不會和另一組相同。
* 一定要存雜湊而不是原文。實測填滿 5 組屬性時，原文會超過 B-tree 索引 2,704 bytes 的上限，寫入直接失敗。

**貨號是建立商品的自然鍵**：商品 ID 由後端產生，回應遺失後重送會因貨號重複得到 `409 SKU_CODE_EXISTS`，操作者改以貨號查詢確認。沒有帶 SKU 的草稿沒有這層保護，重送會多一份草稿。

### 2.3 圖片網址

只做字串檢查，不解析 DNS、不連線。全部符合才接受，否則 `400`：

1. 長度最多 2,048，能以標準 URI 規則解析，沒有控制字元、空白或反斜線。
2. 協定是 `https`，沒有帳號密碼，沒有指定埠或為 443。
3. 主機只含英數、連字號與句點（中文網域先轉 punycode），至少兩段、每段 1 至 63 字元，**最後一段必須以英文字母開頭**，結尾不可有句點。
4. 主機不是 `localhost`，也不以 `.localhost`、`.local`、`.internal` 結尾。

第 3 點一次擋掉所有 IP 寫法。只檢查「最後一段不是純數字」不夠：實測瀏覽器所用的 URL 規則會把 `https://127.0.0.0x1/` 當成 `127.0.0.1`。

**已接受的風險**：外部圖片的內容可能事後被換掉；圖片主機看得到買家的 IP。畫面必須加 `referrerpolicy="no-referrer"`。P1 改為自管圖片後消除。

## 三、資料模型

ID 都是 `VARCHAR(64) COLLATE "C"`，時間都是 `TIMESTAMPTZ`，由程式的 `Clock` 提供，不設預設值。`NN` 表示不可為空。兩個 Schema 之間沒有外鍵。

### 3.1 `mercato_catalog`

```mermaid
erDiagram
    category |o--o{ category : "上層"
    category ||--o{ product : "掛載"
    product ||--o{ sku : "規格"
    product ||--o{ product_image : "圖片"
    category {
        varchar category_id PK "64"
        varchar parent_id FK "64，根層為空"
        varchar name "100 NN"
        varchar name_key "新增 text NN，正規化名稱"
        text_array path "NN，根到自己"
        bigint version "新增 NN"
        timestamptz created_at "NN"
        timestamptz updated_at "新增 NN"
    }
    product {
        varchar product_id PK "64"
        varchar seller_id "新增 64 NN"
        varchar category_id FK "64 NN"
        varchar title "200 NN"
        text description "NN"
        varchar brand "新增 100"
        varchar status "16 NN"
        bigint version "NN"
        timestamptz listed_at "最近上架時間"
        timestamptz created_at "NN"
        timestamptz updated_at "NN"
    }
    sku {
        varchar sku_id PK "64"
        varchar product_id FK "64 NN"
        varchar seller_id FK "64 NN，副本"
        integer position "NN"
        varchar sku_code "新增 64 NN"
        jsonb attributes "新增 NN"
        varchar spec_key "新增 64 NN"
        varchar image_url "新增 2048"
        varchar status "16 NN"
        bigint price_minor "NN"
        varchar currency "3 NN"
        bigint price_version "NN"
        timestamptz created_at "NN"
        timestamptz updated_at "NN"
    }
    product_image {
        varchar product_id PK, FK "新增表 64"
        integer position PK "1 至 10"
        varchar url "2048 NN"
        boolean is_primary "NN"
    }
```

`sku.spec_name` 移除，`specName` 由程式組出。

| 表 | 新增或修改的約束與索引 | 擋下什麼 |
| ----- | ----- | ----- |
| `product` | `UNIQUE (product_id, seller_id)` | 供 SKU 的複合外鍵參照 |
| `product` | `status` CHECK 加入 `ARCHIVED` | |
| `product` | `listed_at` CHECK 改為：`DRAFT` 必須為空；`ACTIVE`、`INACTIVE` 必須有值；`ARCHIVED` 不限 | 草稿可直接封存 |
| `sku` | FK `(product_id, seller_id)` → `product (product_id, seller_id)`，取代原本的單欄 FK | SKU 與商品賣家不同；已有 SKU 時改商品的賣家 |
| `sku` | 唯一索引 `(seller_id, lower(sku_code))` | 貨號重複 |
| `sku` | `UNIQUE (product_id, spec_key)` | 規格重複，含停售的 |
| `sku` | `attributes` CHECK：是 JSON 陣列且最多 5 個元素 | |
| `sku` | `position` CHECK：1 至 100 | 第 101 個 SKU（SKU 不會刪除，`position` 只會遞增） |
| `sku` | `price_minor` CHECK：最多 10,000,000,000 | 超過 1 億元 |
| `product_image` | PK `(product_id, position)`；`position` 1 至 10；部分唯一索引 `(product_id) WHERE is_primary` | 超過 10 張、兩張主圖 |
| `category` | `UNIQUE NULLS NOT DISTINCT (parent_id, name_key)` | 同層同名，**包含根層** |
| `category` | `cardinality(path)` 須為 1 至 3；`version >= 1` | 第 4 層 |
| `product` | 索引 `(created_at DESC, product_id)`；`(category_id, created_at DESC, product_id)` 取代 `idx_product_category` | 後台清單、分類檢查 |

* 上表的複合外鍵、同層同名、貨號、規格、圖片、深度與 `listed_at` 約束都已實測會擋下。
* 資料庫表達不了、由程式負責：商品只掛葉節點、最後一個 `ACTIVE` SKU、屬性名稱一致。SKU 數量與價格上限由資料庫把關，程式仍要先檢查，才能回 `400`。
* 價格下限、整數元、`price_version`、`uq_sku_position` 等既有約束不變。其餘格式類 CHECK、欄位型別與索引用途見[細部資料庫設計](../catalog/db-schema.md)。整份更新圖片時，先刪除該商品的圖片再寫入。

### 3.2 `mercato_search`

讀模型，隨時可以刪掉重建。

```mermaid
erDiagram
    product_index {
        varchar product_id PK "64"
        bigint version "NN"
        boolean visible "NN"
        varchar title "200 NN"
        varchar brand "新增 100"
        text brand_key "新增，正規化品牌"
        varchar primary_image_url "新增 2048"
        varchar category_id "64 NN"
        text_array category_path "NN"
        varchar currency "3"
        bigint min_price_minor "可售 SKU 最低價"
        bigint max_price_minor "可售 SKU 最高價"
        bigint_array sku_prices "NN"
        text_array active_sku_ids "新增 NN"
        timestamptz listed_at ""
        text title_text "NN"
        text base_text "新增 NN，名稱＋品牌"
        text search_text "NN，名稱＋品牌＋規格值"
        text_array tokens "NN"
    }
    category_index {
        varchar category_id PK "新增表 64"
        bigint version "NN"
        varchar name "100 NN"
        text name_text "NN，SearchText 處理後"
        boolean deleted "NN，墓碑"
    }
```

* 兩張表之間沒有外鍵，因為事件可能先後不一。
* 既有的 GIN `(tokens, category_path)` 與三個排序索引不變；新增 `(brand_key, listed_at DESC, product_id) WHERE visible`。全部都是 `WHERE visible` 的部分索引。
* `category_index` 只有幾百到幾千列，直接掃描，不另建索引。

## 四、寫入流程

### 4.1 鎖與檢查順序

**鎖順序固定為「分類 → 商品 → SKU、圖片、審計、Outbox」。**

| 操作 | 鎖 |
| ----- | ----- |
| 建立商品、更新商品基本資料 | 目標分類 `FOR SHARE` → 商品 `FOR UPDATE`（建立時沒有商品列可鎖） |
| 改狀態、改價、SKU 異動 | 商品 `FOR UPDATE` |
| 新增子分類 | 上層分類 `FOR UPDATE` |
| 更名、刪除分類 | 該分類 `FOR UPDATE` |

* 一次建立多個 SKU 時，依 `lower(sku_code)` 排序寫入（`position` 仍照請求順序）。否則兩個請求以相反順序寫入相同的貨號會互相死鎖。
* 同一筆交易要異動多個商品時，依商品 ID 排序〔已實作的規定〕。

**取得鎖之後**，依下列順序回第一個不符的結果：

1. `400`：格式、範圍、請求內容引用了不存在的分類，以及第 4 層分類（建立分類不帶版本，上層的層數也不會變）。
2. `404`：網址上的商品、SKU（或 SKU 不屬於該商品）、分類不存在。
3. 商品已封存：`INVALID_STATUS_TRANSITION`。唯一放行的是更新基本資料，且除了 `categoryId` 其他欄位都與現況相同。
4. `VERSION_CONFLICT`。
5. `400`：新增後會有第 101 個 SKU。建立商品的請求本身就超過 100 個時，屬於第 1 項。
6. 內容或狀態與現況相同：回 `200` 與現況，不加版本，不寫事件，不寫成功審計。
7. 其他 `409`，依[錯誤碼表](#65-錯誤碼)由上到下。

因此回應遺失後以舊版本重送，會得到 `VERSION_CONFLICT`，不會重複執行；重新讀取即可確認。

### 4.2 併發改價與樂觀鎖

```mermaid
sequenceDiagram
    autonumber
    participant A as 營運 A
    participant B as 營運 B
    participant C as catalog
    participant D as PostgreSQL
    participant R as Outbox Relay
    participant S as search

    par 都看到 version 7
        A->>C: 改 SKU 1 的價格，expectedVersion 7
    and
        B->>C: 改 SKU 2 的價格，expectedVersion 7
    end
    C->>D: 交易 1：FOR UPDATE 鎖商品
    C->>D: 交易 2：FOR UPDATE 鎖商品（等待）
    C->>D: 交易 1：版本相符，更新價格與 price_version，version 變 8
    C->>D: 交易 1：寫成功審計與事件（version 8），COMMIT
    C-->>A: 200，version 8
    D-->>C: 交易 2 取得鎖，讀到 version 8
    C->>D: 交易 2：ROLLBACK，再以獨立交易寫 DENIED 審計
    C-->>B: 409 VERSION_CONFLICT，附 currentVersion
    R->>S: 投遞 version 8 的完整商品
    S->>D: Inbox 去重，version 較大才更新索引
    Note over R,S: 詳情與結帳在 COMMIT 後立即是新價，搜尋約數秒後更新
```

SKU 沒有自己的版本，所以改不同 SKU 也會衝突，理由見 [ADR-0011](../adr/ADR-0011-product-aggregate-boundary.md)。`price_version` 只在該 SKU 價格改變時加一，供結帳判斷變價，不用於樂觀鎖。

### 4.3 併發停售最後兩個 `ACTIVE` SKU

```mermaid
sequenceDiagram
    autonumber
    participant T1 as 交易 1（停售 SKU 1）
    participant T2 as 交易 2（停售 SKU 2）
    participant D as mercato_catalog

    T1->>D: FOR UPDATE 鎖商品（ACTIVE）
    T2->>D: FOR UPDATE 鎖商品
    Note over T2,D: 等待交易 1
    T1->>D: 另一句 SQL：扣除 SKU 1 還有幾個 ACTIVE
    D-->>T1: 1 個
    T1->>D: 停售 SKU 1，version 加 1，審計與事件，COMMIT
    D-->>T2: 取得鎖，讀到新的 version
    T2->>T2: ROLLBACK，回 409 VERSION_CONFLICT
    Note over T2,D: 重新載入後再停售 SKU 2：版本相符，但扣除 SKU 2 是 0 個，回 409 LAST_ACTIVE_SKU
```

* 計數一定要在**取得鎖之後、用另一句 SQL** 執行，隔離等級維持 `READ COMMITTED`。每句 SQL 只看得到它開始時已提交的資料；把計數寫在 `FOR UPDATE` 同一句，等鎖的那一方看到的是等待前的舊數字。
* 實測：不鎖商品，或把計數與 `FOR UPDATE` 寫在同一句，兩邊都會成功，剩下 0 個；分成兩句則只有一邊成功。
* `expectedVersion` 一律必填，模組內部呼叫也一樣，所以後到的一方會先遇到版本衝突。測試不變量是「至少剩一個 `ACTIVE`」。

### 4.4 掛商品與新增子分類同時發生

```mermaid
sequenceDiagram
    autonumber
    participant P as 掛商品到分類 C
    participant K as 在 C 底下新增子分類
    participant D as mercato_catalog

    alt 掛商品先取得鎖
        P->>D: FOR SHARE 鎖 C
        K->>D: FOR UPDATE 鎖 C（等待）
        P->>D: C 沒有子分類，寫入商品，COMMIT
        D-->>K: 取得鎖
        K->>D: C 底下有商品嗎
        D-->>K: 有
        K->>K: ROLLBACK，回 409 CATEGORY_HAS_PRODUCTS
    else 新增子分類先取得鎖
        K->>D: FOR UPDATE 鎖 C
        P->>D: FOR SHARE 鎖 C（等待）
        K->>D: C 沒有商品，寫入子分類，COMMIT
        D-->>P: 取得鎖
        P->>D: C 有子分類嗎
        D-->>P: 有
        P->>P: ROLLBACK，回 409 CATEGORY_NOT_LEAF
    end
```

* 兩種鎖互斥，後到的一方一定看得到先到者的結果，不會兩邊都成功。多個商品同時掛到同一分類都是 `FOR SHARE`，不互相等待。
* 刪除分類也用 `FOR UPDATE`。若刪除先完成，掛商品的一方鎖不到任何列，回 `400`（分類不存在）；即使程式漏了檢查，外鍵仍會擋下。
* 四種先後順序都已實測。
* 分類沒有改變時不檢查葉節點，讓掛在非葉節點的既有商品仍可編輯。

## 五、搜尋

### 5.1 關鍵字規則〔已實作〕

商品與關鍵字用同一套規則（[`SearchText`](../../mercato-core/modules/search/src/main/java/io/github/joe830507/mercato/search/internal/SearchText.java)）：

1. NFKC 正規化並轉小寫，全形與半形、大小寫視為相同。不轉換繁簡。
2. 字母與數字以外都視為空白，`%`、`_`、emoji 沒有特殊意義。
3. 每個詞拆成**單字**與**相鄰兩字**存入 `tokens`，用 GIN 索引查詢。

| 關鍵字 | 查詢方式 |
| ----- | ----- |
| 一或兩個字，例如「鍋」、「耳機」 | 直接比對 |
| 三個字以上，例如「無線耳機」 | 先用 `無線`、`線耳`、`耳機` 縮小範圍，再確認原文包含整個詞 |
| 英數，例如 `1000xm5` | 相同；可以是詞的一部分，找得到 `WH-1000XM5` |
| 多個詞 | 以空白分開，全部符合，可分散在不同欄位 |
| 只有符號或 emoji | 沒有結果 |

已知限制：`air` 會找到 `chair`；符號會把詞分開，`WH1000XM5` 找不到 `WH-1000XM5`。不用 `pg_trgm`，因為它至少要三個字才能有效使用索引。

〔新增〕`keyword`、`brand`、`categoryId` 含 `\u0000` 等控制字元一律回 `400`；目前是當成空白處理。

### 5.2 比對範圍與排序

每個詞必須出現在**名稱、品牌、可售 SKU 的規格值**，或**所屬分類（含上層）的名稱**。品牌與分類是〔新增〕。

* 分類名稱不寫進商品索引，否則改一個分類名就要更新底下所有商品。查詢時先從 `category_index` 找出名稱含這個詞的分類 ID，再看商品的 `category_path` 有沒有這些 ID。
* **相關度**：名稱完全相同（3）→ 名稱包含全部詞（2）→ 名稱、品牌、分類合起來包含全部詞（1）→ 需要規格值才符合（0）。同級以最新上架優先。
* **預設排序**：有關鍵字是 `RELEVANCE`，沒有是 `NEWEST`。沒有關鍵字卻指定 `RELEVANCE` 時等同 `NEWEST`。
* **價格**：任一可售 SKU 的價格在區間內（含上下限）即符合。`PRICE_ASC`、`PRICE_DESC` 都用最低價。所有排序最後以商品 ID 由小到大決定。
* **分類篩選**含所有子分類；不存在的分類回空清單。**品牌篩選**是正規化後完整比對，一次一個；與 `SearchText` 不同，它保留符號，所以 `AT&T` 與 `ATT` 是不同品牌。
* **游標**記錄上一頁最後一筆的位置，並綁定查詢條件（含品牌）與排序；換條件或被改過回 `400`。

### 5.3 一次搜尋

```mermaid
sequenceDiagram
    autonumber
    participant U as 買家
    participant S as search
    participant D as mercato_search
    participant I as inventory.api

    U->>S: GET /api/v1/search/products?keyword=耳機 nova
    S->>S: 驗證參數與游標，SearchText 拆詞
    S->>D: 每個詞對應到哪些未刪除的分類 ID
    D-->>S: 耳機對應 cat_headphones，nova 沒有
    S->>D: 查 product_index，取 size + 1 筆
    D-->>S: 商品與 active_sku_ids
    opt 這一頁有商品
        S->>I: findInStockSkuIds(這一頁全部可售 SKU)
        I-->>S: 有貨的 SKU ID
    end
    S-->>U: items（各含 inStock）、nextCursor
```

查詢形狀（`t0` 是「耳機」，對應到分類；`t1` 是「nova」，沒有對應的分類，就省略 `OR`）：

```sql
SELECT * FROM (
  SELECT ...,
         CASE WHEN title_text = :keyword THEN 3
              WHEN strpos(title_text, :t0) > 0 AND strpos(title_text, :t1) > 0 THEN 2
              WHEN (strpos(base_text, :t0) > 0 OR category_path && :c0)
                   AND strpos(base_text, :t1) > 0 THEN 1
              ELSE 0 END AS rank
    FROM mercato_search.product_index
   WHERE visible
     AND (tokens @> :k0 OR category_path && :c0)
     AND (tokens @> :k1 AND strpos(search_text, :t1) > 0)
  OFFSET 0
) matches
ORDER BY rank DESC, listed_at DESC, product_id
LIMIT :size_plus_one
```

* 預期計畫是同一個 GIN 索引的 `BitmapOr`，再依 `OFFSET 0` 先篩選後排序。原型已實測，見 [5.7](#57-查詢計畫與實測)；正式 SQL 仍**待實測**，要列入 `SearchPlanTest`。
* 所有外部輸入都用參數綁定，不組進 SQL 字串。

### 5.4 缺貨標示〔新增〕

* 庫存不進索引，每次查完一頁再向 `inventory` 即時查詢。`inStock` 為真的條件是任一可售 SKU 的可用量大於 0；沒有庫存列視為缺貨。它只供顯示，能不能買以結帳預留為準。
* 搜尋時查詢庫存失敗，整個請求回 `503 SERVICE_UNAVAILABLE`，不可當成缺貨。
* **一頁最多**：預設 20 個商品 × 100 個 SKU＝2,000 個；`size=100` 時 10,000 個。一般商品只有幾個 SKU。實測從 100 萬列以主鍵批次查 2,000 個約 16 ms、10,000 個約 63 ms，可接受。
* 商品詳情本體不含庫存，才能快取；畫面另外呼叫 `GET /api/v1/inventory/availability`。

### 5.5 索引更新

〔已實作〕

* Inbox 擋掉重複事件；`version` 比較擋掉較舊的事件。
* **事件本身不合規格**（格式錯誤、不支援的 `schemaVersion`、缺必填欄位、商品 ID 或版本不符）時拋出 `NonRetryableEventException`，直接轉 `FAILED`。修正後可重送；同一商品的後續事件會等待，其他商品不受影響。
* 寫入時的錯誤（例如資料庫中斷）照常重試。
* 不可見的商品（草稿、下架、封存）也留在索引並標為不可見，避免遲到的舊事件讓它重新出現。

〔新增〕**分類事件** `mercato.category.changed`

* 以 `version` 判斷新舊後寫入 `category_index`。刪除時把 `deleted` 設為真並保留這一列（墓碑），遲到的舊事件版本較小，不會讓分類復活。分類 ID 因此不可重複使用。
* **商品事件比分類事件早到**：`category_path` 已隨商品寫入，分類篩選立即可用；只有「以分類名稱搜尋」要等分類事件寫入後才找得到。下一次查詢自動生效，不需要補更新商品。
* 分類改名同理：只更新 `category_index` 一列，底下商品不動。

### 5.6 重建

`SearchModuleApi.rebuildIndex()`，或以 `MERCATO_SEARCH_REBUILD_ON_STARTUP=true` 啟動一次。維持啟動參數，不開 API。

1. 〔新增〕**先重建分類表**，單一交易：鎖住 `category_index` 現有的列，**再**讀 `catalog.listCategories()`；版本相同或較新就覆寫；一開始鎖住、但 `catalog` 已沒有的列標為刪除。先鎖再讀，讀到的不會比表內舊。期間由事件新增的列不在鎖住的範圍內，不會被誤標。
2. 〔已實作〕**再重建商品**：每批 500 個、每批一筆交易，先刪除這個範圍的索引，**再**讀一次商品，然後寫入。已套用到索引的事件在 `catalog` 一定更早提交，所以讀到的不會比索引舊；同時到達的事件等這批完成後再以版本比較。

查詢只會看到整批的舊資料或新資料。中斷後重跑即可。修改 `SearchText` 或索引欄位後必須重建。

### 5.7 查詢計畫與實測

兩個刻意的設計〔已實作〕：

* **每次都依實際條件規劃**（`plan_cache_mode = force_custom_plan`），避免改用不看條件值的共用計畫。
* **有關鍵字時先找出符合的商品再排序**（`OFFSET 0`）。否則 PostgreSQL 可能沿排序索引逐筆找，實測 0.5% 的「耳機」因此花 34 ms；改成先查關鍵字後是 2 ms。

**A. 現有程式的實測（加入品牌與分類比對之前量的）**。Docker Desktop、`postgres:16-alpine` 預設設定、333,334 個商品（1,000,002 個 SKU），每種只跑一次，只用來判斷索引，不是 P0b 的效能數據。

| 關鍵字 | 符合商品 | 使用的索引 | 相關度排序 | 其他排序 |
| ----- | ----- | ----- | ----- | ----- |
| 耳機（兩字） | 1,667 | GIN | 9.5 ms | 1.4–2.0 ms |
| 鍋（單字） | 334 | GIN | 0.7 ms | 0.4 ms |
| 無線耳機 | 103 | GIN | 0.6 ms | 0.5–0.6 ms |
| 耳機 nova | 176 | GIN | 1.2 ms | 0.8–1.0 ms |
| zz-1234（沒有結果） | 0 | GIN | 0.4 ms | 0.2–0.3 ms |
| 耳機＋分類＋價格 | 最多 151 | GIN | 1.1 ms | 0.6–0.9 ms |
| 喇叭（常見詞） | 11,080 | GIN | 45 ms | 10–11 ms |
| 黑色（每個商品都有） | 333,334 | 全表掃描 | 310 ms | 275–288 ms |
| 只有分類 | 約 1,700 | 排序索引 | – | 4–25 ms |
| 沒有條件 | 333,334 | 排序索引 | – | 0.1 ms |

重現：`./mvnw -B test -pl modules/search -am -Dtest=SearchPlanTest -Dsurefire.failIfNoSpecifiedTests=false -Dmercato.search.plan-products=333334`

**B. 分類比對的 SQL 原型**。同樣 333,334 個商品，資料以 SQL 產生，分布仿照 `SearchPlanTest`，不經 Java；`fsync=off`、快取已熱，只看計畫形狀，不可與 A 直接比較。

| 查詢 | 符合商品 | 計畫 | 時間 |
| ----- | ----- | ----- | ----- |
| 耳機，沒有對應的分類，相關度 | 1,666 | GIN | 3.4 ms |
| 耳機，對應一個葉分類，相關度 | 3,334 | GIN `BitmapOr` | 6.4 ms |
| 無線耳機，對應一個葉分類，最新 | 1,785 | GIN `BitmapOr` | 5.2 ms |
| 耳機（對應分類）＋nova，最新 | 321 | GIN `BitmapOr` | 3.8 ms |
| 兩個詞都對應到分類，最新 | 345 | GIN `BitmapOr` | 10.7 ms |
| 對應到根分類（約 10% 的商品），相關度 | 34,882 | GIN `BitmapOr` | 93 ms |
| 只有品牌，最新 | 約 33,000 | 品牌索引 | 0.1 ms |

* 對應到大分類的詞會變慢，因為要替每筆計算相關度並排序；幾乎所有商品都符合的詞會掃描全表，已接近 P0b「p95 低於 300 ms」的目標。兩者都留到 P0b 與 OpenSearch 一起評估。
* CI 以 50,000 個商品執行 `SearchPlanTest`，確認選擇性高的關鍵字在每種排序都使用 GIN。

## 六、權限與 API

### 6.1 權限矩陣

| 權限點 | 用途 | `SUPER_ADMIN` | `OPS_ADMIN` | 買家、訪客 |
| ----- | ----- | :-----: | :-----: | :-----: |
| `catalog:product:read`（新增） | 後台查看任何狀態的商品 | ✓ | ✓ | |
| `catalog:product:write` | 建立、編輯、改價、新增與修改 SKU | ✓ | ✓ | |
| `catalog:product:publish`（新增） | 上架、下架、封存、SKU 停售與恢復 | ✓ | ✓ | |
| `catalog:category:write`（新增） | 建立、更名、刪除分類 | ✓ | ✓ | |

都不是保留權限。買家 API 不需要權限點。P2 賣家改用 `requirePermission(code, sellerId)`，別家商品回 `404`。`requirePermission` 屬於 [IAM 過渡步驟 2](iam.md#八從-adminoperator-過渡到權限點)，目前尚未實作，後台 API 要排在它之後。

### 6.2 買家 API

都是 `GET`，不需登入。

| 路徑 | 說明 |
| ----- | ----- |
| `/api/v1/search/products` | 搜尋。每筆含 `productId`、`categoryId`、`title`、`minPriceMinor`、`maxPriceMinor`、`currency`；新增 `brand`、`primaryImageUrl`、`inStock` |
| `/api/v1/products/{productId}` | 商品與可售 SKU；新增 `brand`、`images`、SKU 的 `attributes` 與 `imageUrl`。不回貨號。看不到的商品與不存在一律 `404 NOT_FOUND` |
| `/api/v1/products/categories` | 全部分類，上層排在子分類之前 |
| `/api/v1/inventory/availability?skuIds=a,b`（新增） | 1 至 100 個 SKU，逗號分隔，重複的合併。回 `items[]`：`skuId`、`inStock`，不回數量；不存在的 SKU 回 `false`。由 `inventory` 提供，須加入 `IamSecurityConfiguration` 的公開路徑 |

| 搜尋參數 | 說明 |
| ----- | ----- |
| `keyword` | 最多 100 字；空白視為沒有條件 |
| `categoryId`、`brand`（新增） | 見 [5.2](#52-比對範圍與排序) |
| `minPriceMinor`、`maxPriceMinor` | 單位是分，含上下限；負數或下限大於上限回 `400` |
| `sort` | `RELEVANCE`、`NEWEST`、`PRICE_ASC`、`PRICE_DESC` |
| `size`、`cursor` | 1 至 100，預設 20；最後一頁的 `nextCursor` 為 `null` |

輸入不合法回 `400 INVALID_REQUEST`，不自動修正，包含無法解碼的 `%zz`。P0a 沒有上傳功能，維持 `spring.servlet.multipart.enabled=false`；開啟時，損壞的 multipart 內容會讓 Tomcat 丟出無法逐一辨認的例外而回 500。

### 6.3 後台商品 API〔新增〕

前綴 `/api/v1/admin/catalog`。寫入成功都回**完整商品**（含全部 SKU、圖片與新的 `version`）。除了建立，寫入都必須帶 `expectedVersion`，指的是**商品**的版本。「特有錯誤」省略 `404`、`VERSION_CONFLICT` 與封存後的 `INVALID_STATUS_TRANSITION`。

| 方法與路徑 | 權限點 | 重要欄位 | 成功 | 特有錯誤 |
| ----- | ----- | ----- | :-----: | ----- |
| `GET /products` | `:product:read` | 篩選 `status`、`categoryId`（含子分類）、`skuCode`（完整比對，不分大小寫）；`size`、`cursor` | 200 | |
| `GET /products/{productId}` | `:product:read` | 任何狀態，含停售 SKU、貨號 | 200 | |
| `POST /products` | `:product:write` | `title`、`description`、`categoryId`、`brand`、`images[]`、`skus[]`（可為空） | 201 | `CATEGORY_NOT_LEAF`、三種 `SKU_*` |
| `PUT /products/{productId}` | `:product:write` | 整份的 `title`、`description`、`categoryId`、`brand`、`images[]` | 200 | `CATEGORY_NOT_LEAF`、`PRIMARY_IMAGE_REQUIRED` |
| `POST /products/{productId}/publish` | `:product:publish` | | 200 | `NO_ACTIVE_SKU`、`PRIMARY_IMAGE_REQUIRED` |
| `POST /products/{productId}/unpublish` | `:product:publish` | `reason` **必填** | 200 | `INVALID_STATUS_TRANSITION`（草稿） |
| `POST /products/{productId}/archive` | `:product:publish` | `reason` **必填** | 200 | |
| `POST /products/{productId}/skus` | `:product:write` | `skuCode`、`attributes[]`、`imageUrl`、`priceMinor`、`currency`、`status`（預設 `ACTIVE`） | 201 | 三種 `SKU_*` |
| `PUT /products/{productId}/skus/{skuId}` | `:product:write` | 整份的 `skuCode`、`attributes[]`、`imageUrl` | 200 | 三種 `SKU_*` |
| `POST /products/{productId}/skus/{skuId}/price` | `:product:write` | `priceMinor`、`currency` | 200 | |
| `POST /products/{productId}/skus/{skuId}/activate` | `:product:publish` | | 200 | |
| `POST /products/{productId}/skus/{skuId}/deactivate` | `:product:publish` | | 200 | `LAST_ACTIVE_SKU` |

* **封存商品改分類**：用同一個 `PUT /products/{productId}`，其他欄位照原值送回；有任何其他欄位不同就回 `409 INVALID_STATUS_TRANSITION`。
* `reason` 去除前後空白後 5 至 500 字；選填的操作有填就用同一規則。後端產生 `prd_`、`sku_`、`cat_` 加 UUIDv7（32 位十六進位）的 ID，長度 36，因此 100 個 SKU 的庫存查詢網址約 3.8 KB，低於 Tomcat 預設的 8 KB。
* 清單由新到舊（`created_at DESC, product_id`），回 `items`、`nextCursor`、`hasMore`，每筆是摘要：ID、名稱、狀態、分類、品牌、主圖、SKU 數、價格區間、`version`。
* 沒有刪除商品、刪除 SKU、重建索引的 API。

### 6.4 後台分類 API〔新增〕

| 方法與路徑 | 權限點 | 重要欄位 | 成功 | 特有錯誤 |
| ----- | ----- | ----- | :-----: | ----- |
| `POST /categories` | `catalog:category:write` | `name`、`parentId`（根層為空）、`reason` 選填 | 201 | `CATEGORY_HAS_PRODUCTS`、`CATEGORY_NAME_EXISTS` |
| `PUT /categories/{categoryId}` | `catalog:category:write` | `name`、`expectedVersion`、`reason` 選填 | 200 | `CATEGORY_NAME_EXISTS` |
| `DELETE /categories/{categoryId}?expectedVersion=` | `catalog:category:write` | 不需要原因 | 204 | `CATEGORY_HAS_CHILDREN`、`CATEGORY_HAS_PRODUCTS` |

建立與更名回該分類（含 `version`）。後台讀取沿用買家的分類清單，回應新增 `version`。不能改上層：商品事件直接帶完整的分類路徑，搬移分類就要更新底下所有商品的事件與索引。

### 6.5 錯誤碼

通用錯誤照 `mercato.md` 第六節；`400` 可附 `details.errors[]`，格式同 [IAM 7.3](iam.md#73-錯誤碼)。**請求內容有錯回 `400`，目標目前的狀態不允許回 `409`**。

| `409` 代碼 | 情況 |
| ----- | ----- |
| `INVALID_STATUS_TRANSITION`（既有，擴大用途） | 不在狀態圖上的轉換，或商品已封存 |
| `VERSION_CONFLICT`（既有） | `expectedVersion` 不是最新；`details.currentVersion` |
| `CATEGORY_NOT_LEAF`（新增） | 把商品掛到有子分類的分類 |
| `CATEGORY_HAS_CHILDREN`（新增） | 刪除有子分類的分類 |
| `CATEGORY_HAS_PRODUCTS`（新增） | 在有商品的分類新增子分類，或刪除有商品的分類；含任何狀態的商品 |
| `CATEGORY_NAME_EXISTS`（新增） | 同一層已有同名分類 |
| `SKU_SPEC_NAMES_MISMATCH`（新增） | 屬性名稱與同商品其他 SKU 不一致 |
| `SKU_SPEC_DUPLICATE`（新增） | 同商品已有相同的規格組合 |
| `SKU_CODE_EXISTS`（新增） | 同一賣家已有這個貨號 |
| `NO_ACTIVE_SKU`（新增） | 上架時沒有可售 SKU |
| `PRIMARY_IMAGE_REQUIRED`（新增） | 上架時沒有主圖，或移除上架中商品的主圖 |
| `LAST_ACTIVE_SKU`（新增） | 停售上架中商品的最後一個可售 SKU |

常見的 `400`：不存在的 `categoryId` 或 `parentId`、第 4 層分類、超過 100 個 SKU、超過 5 組屬性、圖片網址不合規則。`catalog` 以自己的例外處理器把 `CatalogException` 轉成 `409`，不讓 `iam` 認識商品的錯誤。

## 七、模組契約與事件

### 7.1 模組 API

| 介面 | 變更 |
| ----- | ----- |
| `CatalogModuleApi` 讀取 | `findSkus`、`findProducts`、`listProductIds`、`listCategories` 方法不變，回傳值多了欄位 |
| `CatalogModuleApi` 寫入 | 除了建立商品與建立分類，所有異動都必填 `expectedVersion`；`renameSku` 改為 `updateSku`；新增 `renameCategory`、`deleteCategory`。**只供範例資料與測試使用，不檢查權限、不寫審計**；後台 API 由 `catalog` 內部的服務在外層開交易，一併寫審計 |
| `NewProduct`、`NewSku` | `sellerId` 移到 `NewProduct`；新增 `brand`、`images`、`skuCode`、`attributes`、`imageUrl`、`status`；移除 `specName` |
| `Category` | 新增 `version` |
| `CatalogException.Reason` | 對應 [6.5](#65-錯誤碼) 的新增代碼；`INVALID_STATUS_CHANGE` 改名為 `INVALID_STATUS_TRANSITION` |
| `InventoryModuleApi` | 新增 `Set<String> findInStockSkuIds(Collection<String> skuIds)`：一句 SQL、不加鎖，只回可用量大於 0 的 SKU |
| `ProductQuery`、`ProductHit` | 新增 `brand`；新增 `brand`、`primaryImageUrl`、`inStock` |

`SkuSnapshot.sellerId`、`specName`、`priceMinor`、`priceVersion` 的名稱與意義不變，購物車與結帳不需改邏輯；但 `specName` 可能是空字串，最長 512 字，訂單保存的欄位要夠長。

### 7.2 事件

都在 `mercato.catalog.events.v1`。帶完整內容而不是差異，漏看、重複或亂序時只要套用版本最大的那筆。

| | `mercato.product.changed`〔已實作，加欄位〕 | `mercato.category.changed`〔新增〕 |
| ----- | ----- | ----- |
| `aggregateType`／partition key | `product`／商品 ID | `category`／分類 ID |
| `aggregateVersion` | `product.version` | `category.version`；刪除時再加 1 |
| `idempotencyKey` | `<商品 ID>:v<版本>:changed` | `category:<分類 ID>:v<版本>:changed` |
| `data` | `ProductSnapshot` | `categoryId`、`parentId`、`name`、`path`、`version`、`deleted` |

分類的 `idempotencyKey` 要加前綴，因為 Outbox 對這個欄位有全域唯一約束，商品與分類的 ID 相同時會互相衝突。

**商品事件新增欄位**：`schemaVersion` 維持 1，不移除、不改名。讀到舊事件時這樣補：

| 新欄位 | 舊事件缺少時 |
| ----- | ----- |
| `sellerId` | 取第一個 SKU 的賣家；沒有 SKU 就保留空值 |
| `brand`、`images` | 空值、空清單 |
| SKU 的 `attributes` | `specName` 不是空的就轉成一組「規格」，否則空清單 |
| SKU 的 `skuCode`、`imageUrl` | `skuId`、空值 |

* `ProductSnapshot` 的 `listedAt` 檢查要放寬，允許 `ARCHIVED` 為空。
* PR #20（尚未合併）在 `SkuSnapshot` 限制 `specName` 最多 200 字，要改為 512，否則規格填滿的商品事件會直接 `FAILED`。

**部署順序**：舊程式讀不懂 `ARCHIVED`，會把事件判為格式錯誤並擋住該商品的後續事件。

1. 先讓所有會讀商品事件的程式升級到認得 `ARCHIVED`、新欄位與新長度的版本。
2. 確認舊實例都已停止，再開放封存 API。
3. 舊程式會略過分類事件並視為完成，之後不會補送，所以部署後必須重建一次索引。

目前只有單體一個部署單位，停掉舊實例再啟動新版，就滿足前兩步。

**大小**：以 100 個 SKU、每個 5 組屬性、所有文字與網址填滿計算序列化後的 JSON，中文約 0.65 MB，全部用 4 位元組字元（emoji）約 0.78 MB；其中 SKU 圖片網址占約 0.2 MB。

* P0 夠用：`outbox_events.payload` 是 `JSONB`，`outbox-core` 沒有大小檢查，實際商品通常只有數 KB。
* P2 改用 Kafka 時，預設單筆上限約 1 MB，餘裕只剩兩成多，屆時開啟壓縮並把 topic 與 producer 上限調為 2 MB。日後要提高任何欄位上限，先重算這個數字。
* 連續逐一修改 100 個 SKU 會寫出 100 份完整事件，這是可接受的代價；若日後要做批次改價，應做成一次異動、一筆事件。

## 八、審計與可觀測性

### 8.1 審計〔新增〕

透過 `iam.api` 的 `AuditLogWriter`：成功與業務同一筆交易；`404`、`409` 在業務交易回滾**之後**以獨立交易寫 `DENIED`，使用同一個 `action`，`metadata.code` 放錯誤碼。`400` 不寫。

| 對象（`resource_type`） | `action` | 前後狀態白名單 |
| ----- | ----- | ----- |
| `product` | `PRODUCT_CREATE`、`PRODUCT_UPDATE`、`PRODUCT_PUBLISH`、`PRODUCT_UNPUBLISH`、`PRODUCT_ARCHIVE` | `status`、`version`、`sellerId`、`categoryId`、`title`、`brand`、`imageCount`、`skuCount` |
| `sku` | `SKU_CREATE`、`SKU_UPDATE`、`SKU_PRICE_CHANGE`、`SKU_ACTIVATE`、`SKU_DEACTIVATE` | `status`、`version`（商品的）、`skuCode`、`specName`、`priceMinor`、`currency`、`priceVersion`、`imageUrl` |
| `category` | `CATEGORY_CREATE`、`CATEGORY_UPDATE`、`CATEGORY_DELETE` | `name`、`parentId`、`version` |

* 描述與圖片清單不存全文，只在 `metadata` 記 `descriptionChanged`、`imagesChanged`。SKU 另記 `metadata.productId`。
* 建立商品時連同 SKU 只寫一筆 `PRODUCT_CREATE`。建立被拒時還沒有 ID，`resource_id` 填 `unknown`。分類建立被拒，以及網址 ID 格式不符時，`resource_id` 也填 `unknown`。
* **`iam` 的欄位白名單要一併擴充**上表欄位（[IAM 第六節](iam.md#六審計)），否則會被剔除。

### 8.2 指標

後台 SKU API 已支援新增、修改、改價、啟用與停用。告警窗口及門檻見[維運基線](../catalog/operations-baseline.md)。owner 於 2026-12-31 同意同步、搜尋、大量改價或下架三組門檻試跑，依壓力測試與實際流量校準後才定案。正式通知對象與促銷例外待上線前確認。

| `CAT-NFR-005` 類別 | 指標 | 來源 |
| ----- | ----- | ----- |
| 同步失敗 | `mercato_outbox_failed_total{topic}`〔已實作〕。商品 ID 看 `ERROR` 日誌 | `outbox-core` |
| 同步積壓與延遲 | `mercato_outbox_pending_events{topic}`、`mercato_outbox_oldest_pending_seconds{topic}`〔已實作〕，定時查詢後快取，不在每次抓取時計算 | `outbox-core` |
| | `mercato_search_index_delay_seconds`〔已實作〕：事件 `occurredAt` 到索引寫入 | `search` |
| 異常改價或下架 | `mercato_catalog_price_changes_total{direction}`、`mercato_catalog_price_drop_ratio`（降幅分布）〔已實作〕，`direction` 為 `up`、`down` | `catalog`，提交後遞增 |
| | `mercato_catalog_status_changes_total{action}`〔已實作〕，`action` 為 `publish`、`unpublish`、`archive`、`sku_deactivate` | `catalog`，提交後遞增 |
| 搜尋健康 | `http_server_requests_seconds{uri="/api/v1/search/products"}`，histogram 只開在這個路徑〔已實作〕 | Spring Boot |

商品 ID、SKU ID、操作者不可當標籤，否則時間序列會無限增加；要追查個別商品就查日誌與審計。

## 九、由現況演進

1. **`iam`**：擴充審計白名單；公開庫存路徑。**不需要 migration**：[6.1](#61-權限矩陣) 標「新增」的三個權限點，IAM 的 [`V3`](../../mercato-core/modules/iam/src/main/resources/db/migration/iam/V3__create_identity_and_rbac_tables.sql) 已建立並指派給 `OPS_ADMIN`、`SUPER_ADMIN`。
2. **`catalog` V3**，一次完成，**不回填舊資料**。P0 沒有正式環境，現有資料都可重建。先檢查 `category`、`product`、`sku` 是否都是空的；有任何資料就中止並提示重設開發資料庫，不自動刪除。
3. **`search` V3**：清空並加欄位、建 `category_index`。`inventory` 不需要 migration，但新增 HTTP 端點與 web 相依。
4. 讀取端先支援新欄位與 `ARCHIVED`，再開放寫入（[部署順序](#72-事件)）。
5. 以 `MERCATO_SEARCH_REBUILD_ON_STARTUP=true` 啟動一次。重建完成前搜尋結果不完整。
6. 後台 API 在 IAM 過渡步驟 2 完成後開放。

**範例資料**：以 `MERCATO_SAMPLE_DATA_ENABLED=true` 啟動才載入 [`catalog.json`](../../mercato-core/modules/catalog/src/main/resources/sample-data/catalog.json)，經模組 API 建立。**只在 `category` 是空的時候載入**，分類與商品放在同一筆交易，失敗就全部不留；刪掉範例分類後重新啟動，也不會以相同 ID 重建（分類 ID 不可重複使用，見 [5.5](#55-索引更新)）。改版後要補品牌、貨號、屬性與主圖，否則上架會被 `PRIMARY_IMAGE_REQUIRED` 擋下；現有測試中直接上架的案例也一樣。

## 十、需求追溯

「現有測試」是目前已通過、可沿用的部分，其餘由 Mary 規劃。

| 需求 | 設計位置 | 現有測試 |
| ----- | ----- | ----- |
| `CAT-FR-001` SPU／SKU | [2.2](#22-欄位規則)、[3.1](#31-mercato_catalog) | `CatalogServiceTest`：多規格 |
| `CAT-FR-002` 狀態 | [2.1](#21-狀態圖)、[4.3](#43-併發停售最後兩個-active-sku) | `CatalogServiceTest`：9 種轉換 |
| `CAT-FR-003` 價格 | [2.2](#22-欄位規則)、[4.2](#42-併發改價與樂觀鎖) | `CatalogServiceTest`：100 輪併發改價 |
| `CAT-FR-004` 分類 | [4.4](#44-掛商品與新增子分類同時發生)、[6.4](#64-後台分類-api新增) | |
| `CAT-FR-005` 圖片 | [2.2](#22-欄位規則)、[2.3](#23-圖片網址) | |
| `CAT-FR-006` 可見性、關鍵字、缺貨 | [5.1](#51-關鍵字規則已實作) 至 [5.4](#54-缺貨標示新增) | `ProductSearchTest`（672 種組合）、`SearchTextTest` |
| `CAT-FR-007` 篩選、排序、分頁 | [5.2](#52-比對範圍與排序)、[6.2](#62-買家-api) | `ProductSearchTest`、`CatalogSearchIntegrationTest` |
| `CAT-FR-008` 同步與重建 | [5.5](#55-索引更新)、[5.6](#56-重建)、[7.2](#72-事件) | `ProductIndexerTest`、`ProductIndexerFailureTest`、`IndexRebuildTest`、`CatalogSearchIntegrationTest` |
| `CAT-FR-009` 樂觀鎖 | [4.1](#41-鎖與檢查順序)、[4.2](#42-併發改價與樂觀鎖) | |
| `CAT-FR-010` 審計 | [8.1](#81-審計新增) | |
| `CAT-NFR-001` 模組邊界 | [元件圖](#元件圖)、[7.1](#71-模組-api) | `arch-tests` |
| `CAT-NFR-002` 輸入安全 | [2.3](#23-圖片網址)、[5.1](#51-關鍵字規則已實作) | `CatalogSearchIntegrationTest`：錯誤格式 |
| `CAT-NFR-003` 效能與切換 | [5.7](#57-查詢計畫與實測)；API 不露出 PostgreSQL 細節，游標對外不透明 | `SearchPlanTest` |
| `CAT-NFR-004` 錯誤語意 | [6.5](#65-錯誤碼) | `CatalogSearchIntegrationTest` |
| `CAT-NFR-005` 可觀測性 | [8.2](#82-指標) | |

## 十一、需求差異與待確認

### A. 已決定，PRD 文字要跟著改（James）

| # | PRD 位置 | 決定 |
| ----- | ----- | ----- |
| A1 | `CAT-FR-001`、`009` | SKU 沒有獨立版本號，一律用商品的 `version` |
| A2 | `CAT-FR-006`、`007`、`CAT-NFR-003` | 名稱是 `minPriceMinor`、`maxPriceMinor`，單位是分；第六節第 4 項已定案 |
| A3 | `CAT-FR-005` | 上架缺主圖回 `409 PRIMARY_IMAGE_REQUIRED`；上架中的商品不能移除主圖 |
| A4 | `CAT-FR-005` | 所有 IP 網址一律拒絕，並拒絕帳號密碼與 443 以外的埠 |
| A5 | 第六節第 2 項 | 程式與資料庫早已是 `DRAFT`／`ACTIVE`／`INACTIVE`，只缺 `ARCHIVED` |
| A6 | `CAT-FR-006` | 關鍵字也比對規格值 |
| A7 | `CAT-FR-001` | 同一商品的 SKU 必須用同一組屬性名稱，否則 `409 SKU_SPEC_NAMES_MISMATCH`；已有兩個以上 SKU 時不能再增加維度 |
| A8 | `CAT-FR-002`、`004` | 封存商品唯一可改的是分類；再次封存回 `409` |
| A9 | `CAT-FR-001` | 貨號必填，同一賣家內不分大小寫唯一 |
| A10 | `CAT-FR-004` | 同一層分類名稱不可重複，含根層 |
| A11 | `CAT-FR-001`、`004` | 「`400` 或 `409`」定為：第 4 層分類、第 101 個 SKU 都回 `400` |
| A12 | `CAT-FR-001`、`002`、`004` 的 `409 CONFLICT` | 改用 [6.5](#65-錯誤碼) 的專屬代碼 |
| A13 | `CAT-FR-007` | `PRICE_DESC` 也用最低價排序 |
| A14 | `CAT-FR-002` | 任何商品與 SKU 都沒有刪除 API，未上架過的草稿也只能封存 |
| A15 | 5.3 流程圖 | 先檢查封存與版本，再檢查業務規則；目前的圖順序相反 |
| A16 | `CAT-FR-003` | 補上單價上限 1 億元，避免金額加總超出前端可精確表示的整數 |
| A17 | 第二節 | 權限點補上 `catalog:product:read` |

其他文件也有過時文字，不在這次可修改的範圍：

* `mercato.md` 第 4 項「不需登入的路徑」少了 `GET /api/v1/inventory/availability`；第七節 topic 表的 `mercato.catalog.events.v1` 只寫 `productId`，分類事件用分類 ID。
* `iam-openapi.yaml` 的 `OPS_ADMIN` 回應範例、`docs/iam` 的資料庫與 UI 文件，還沒有三個新權限點。

### B. 已由 owner 決定

| # | 問題 | 決定 |
| ----- | ----- | ----- |
| B1 【已決定】 | 可以用品牌篩選，但沒有任何地方列出品牌，買家不知道能選什麼 | P0 僅支援「點商品卡或詳情頁的品牌名稱，看同品牌商品」，P0 不提供品牌清單 API；後續有需要再另行評估新增 |

## 十二、下一步

**Joe**
* 先做模組契約：快照新欄位與舊事件預設值、`expectedVersion`、`findInStockSkuIds`。購物車分支的測試替身要跟著改。
* PR #20 合併前後都要把 `specName` 上限改為 512。
* 所有寫入走同一個入口：鎖定、依 [4.1](#41-鎖與檢查順序) 檢查、加版本、寫審計與事件。
* 正規化只寫一個共用方法（[2.2](#22-欄位規則)）；範例資料改為只在 `category` 是空的時候以一筆交易載入。

**Hank**
* OpenAPI 依[第六節](#六權限與-api)；買家的分類清單與商品詳情是加欄位，不是新路徑。
* Flyway 依[第三節](#三資料模型)、[第九節](#九由現況演進)與[細部資料庫設計](../catalog/db-schema.md)；V3 只檢查三張表是否為空，不回填。
* `iam` 的審計白名單先合併（權限點不需要 migration，見[第九節](#九由現況演進)）。

**Mary**
* 併發案例：最後兩個 SKU、掛商品對新增子分類（四種順序）、以相反順序建立相同貨號。判斷不變量，不要限定是哪一種 `409`。
* 封存後逐一驗證每個寫入 API 都被拒，只有改分類成功；`PUT` 同時改分類與名稱要被拒。
* 圖片網址加入 `https://127.0.0.0x1/`、`https://2130706433/`、`https://foo.localhost/`、結尾句點與 IPv6。
* 分類事件：先收到刪除再收到舊的更名、商品事件比分類事件早到。

**Dennis**
* 依 [8.2](#82-指標) 校準試跑門檻：積壓、最舊延遲（目標 5 秒內）、單位時間改價與下架次數、降幅。
* 重建索引納入部署步驟，並確認舊實例都停止後才開放封存。
* P0b 壓測加入「關鍵字對應到大分類」與「每個商品 100 個 SKU、`size=100`」。

**Alex**
* 金額一律由分換算成元顯示，輸入時只收整數元；價格篩選也要換算。
* 規格選擇器以屬性名稱分組；商品有兩個以上 SKU 後，畫面不提供增加或改名維度。沒有屬性的單一 SKU 不顯示規格。
* 庫存在詳情頁另外載入，要有載入中與失敗的樣子；列表直接用 `inStock`。
* `VERSION_CONFLICT` 要提示「商品已被更新」並重新載入，保留使用者已輸入的內容；下架與封存要先收原因。
