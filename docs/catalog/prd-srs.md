# 模組二：商品目錄與搜尋（Catalog & Search）PRD & SRS

> **文件用途**：作為 `mercato` 模組二「商品目錄與搜尋（`catalog` + `search`）」的產品需求（PRD）與軟體需求規格（SRS）單一事實來源（SSOT），供架構設計（SA/SD）、介面規格（UI）、後端實作（API/DB）、測試追蹤矩陣（RTM）與維運告警基線直接參照。
> **依據文件**：[`mercato.md`](../mercato.md) v1.5.1、[`ADR-0001`](../adr/ADR-0001-naming-schema-per-module-and-boundary-enforcement.md)、[`docs/iam/prd-srs.md`](../iam/prd-srs.md) v1.1
> **所屬模組**：`catalog`（PostgreSQL Schema：`mercato_catalog`）、`search`（PostgreSQL Schema：`mercato_search`；P0b 升級導入 OpenSearch）
> **版本與狀態**：v1.1（2026-12-29）— 已對齊 SA/SD 定稿（`docs/design/catalog-search.md` §11 A1–A17 與 B1 業主決議）
> **關聯設計文件**：[`docs/design/catalog-search.md`](../design/catalog-search.md)、[`ADR-0011`](../adr/ADR-0011-product-aggregate-boundary.md)
> **需求編號空間**：功能需求 `CAT-FR-001` ～ `CAT-FR-010`、非功能需求 `CAT-NFR-001` ～ `CAT-NFR-005`

---

## 一、文件資訊、需求編號與階段範圍

### 1.1 專案階段與實作邊界

本規格依 `mercato` 階段路線圖明確切分 **P0a、P0b、P1、P2** 之實作範圍與預留邊界，確保 P0a 交易核心簡潔落地，同時在資料模型與 API 契約層預留後續平滑升級空間。

| 階段 | 定位 | 本模組（`catalog` + `search`）涵蓋範圍 |
| :--- | :--- | :--- |
| **P0a（本階段實作）** | 核心目錄與基本搜尋 | SPU／SKU 兩層商品模型、單一固定自營賣家（`seller_id`）、最多 3 層葉節點分類樹、TWD 正整數元基礎售價（1 元至 1 億元，底層與 API 以「分」儲存）、API 接受 HTTPS 圖片 URL（靜態檢驗防 SSRF，拒絕所有 IP／帳密／非 443 埠）、SPU/SKU 狀態機與最後一個 `ACTIVE` SKU 防呆、PostgreSQL 搜尋讀模型（`mercato_search`）與 Outbox 非同步同步、關鍵字（標題／品牌／分類名稱／可售 SKU 規格值）／分類／價格區間／品牌篩選（P0 僅支援點擊品牌名稱看同品牌商品，無品牌清單 API）、游標分頁、商品層級樂觀鎖（`version`）與異動審計留痕 |
| **P0b（搜尋引擎升級）** | 百萬級搜尋驗證 | 導入 **OpenSearch** 取代 PostgreSQL 搜尋讀模型（對外搜尋 API 契約不變）；擴充支援商品描述全文檢索、中文分詞與拼寫容錯；執行 100 萬筆商品規格壓測與效能比較（ADR-0006） |
| **P1（體驗與媒體完善）** | 前後台展示與媒體安全 | S3／MinIO Presigned URL 圖片直傳＋非同步 Magic Bytes 驗真、重編碼 WebP、清除 EXIF 與防圖片炸彈（Decompression Bomb）；多分類掛載與標籤（Tag）；自製 Nuxt 買家前台與 React 管理後台 SPA；銷量／評分排序 |
| **P2（多賣家平台化）** | 平台治理與促銷擴充 | 多賣家自助上架（`SELLER_OWNER` / `SELLER_STAFF` 依 `seller_id` 隔離）、商品上架審核流程（`PENDING_REVIEW`）、平台違規強制下架（`SUSPENDED`）、圖片內容審核／掃毒、促銷模組（Promotion / Coupon / Discount） |

> **促銷模組（Promotion / Coupon / Discount）順位與邊界說明**：
> 促銷、折價券與複雜折扣活動排在 **P0 交易核心穩固之後（P1 末／P2 初期）** 以獨立模組建置。本模組（`catalog` + `search`）**僅維持商品基礎售價**，不在商品或 SKU 資料表中硬塞複雜折扣條件與活動規則；訂單模組（`ordering`）將於訂單明細預留 `unit_price`、`discount_amount`、`final_amount` 價格快照欄位，以利未來無痛串接促銷模組並維持歷史帳務正確性。

### 1.2 需求編號索引（供 QA RTM 與 SA/SD 參照）

#### 功能需求（Functional Requirements）

| 需求編號 | 名稱 | P0a / P0b 範圍 | P1 / P2 預留 |
| :--- | :--- | :--- | :--- |
| `CAT-FR-001` | SPU 與 SKU 兩層商品模型 | 統一 1 SPU + N SKU（單規格亦為 1 SPU + 1 SKU）；SPU 最多 100 個 SKU（超過回 `400`）；貨號（`skuCode`）必填且同賣家不分大小寫唯一（重複回 `409 SKU_CODE_EXISTS`）；SKU 最多 5 組 key/value 規格、同 SPU 所有 SKU 須用同一組屬性名稱（不符回 `409 SKU_SPEC_NAMES_MISMATCH`；≥ 2 個 SKU 時不可增減或改名維度）且規格組合不可重複（重複回 `409 SKU_SPEC_DUPLICATE`）；SKU 無獨立版本號，共用 SPU `version` | P1：多分類／標籤；P2：多賣家 `seller_id` 自助建檔 |
| `CAT-FR-002` | 商品與 SKU 生命週期（狀態機） | SPU：`DRAFT` → `ACTIVE` ↔ `INACTIVE` → `ARCHIVED`（終態，再次封存回 `409 INVALID_STATUS_TRANSITION`，唯一例外為變更分類）；SKU：`ACTIVE` ↔ `INACTIVE`；上架須 ≥ 1 個 `ACTIVE` SKU（否則 `409 NO_ACTIVE_SKU`）且有主圖（否則 `409 PRIMARY_IMAGE_REQUIRED`）；`ACTIVE` SPU 禁停售最後一個 `ACTIVE` SKU（回 `409 LAST_ACTIVE_SKU`）；任何商品與 SKU（含未上架草稿）皆無物理刪除 API，僅能封存 | P2：`PENDING_REVIEW`（送審）、`SUSPENDED`（平台違規強制下架） |
| `CAT-FR-003` | 價格與幣別規則 | P0 僅支援 TWD 正整數元（1 元至 1 億元，單一基礎售價；資料庫、事件、API 皆以「分」為單位，`100` 至 `10,000,000,000` 且須為 100 的倍數）；改價僅影響後續新結帳，不影響已成立訂單歷史成交價 | P1 末／P2：獨立促銷模組；未來多幣別擴充 |
| `CAT-FR-004` | 商品分類樹（最多 3 層） | `OPS_ADMIN` 維護上限 3 層分類樹（第 4 層回 `400`；不強迫滿層）；同層分類名稱不可重複（含根層，重複回 `409 CATEGORY_NAME_EXISTS`）；僅葉節點可掛載商品（父節點掛商品回 `409 CATEGORY_NOT_LEAF`、有商品節點建子分類回 `409 CATEGORY_HAS_PRODUCTS`、禁刪有子分類回 `409 CATEGORY_HAS_CHILDREN` 或有商品回 `409 CATEGORY_HAS_PRODUCTS`）；P0 單商品對應 1 個葉節點 | P1：多分類與標籤（Tag） |
| `CAT-FR-005` | 商品圖片管理與檢驗機制 | P0：API 接受圖片 URL（SPU 最多 10 張、非空清單須剛好 1 張主圖；上架缺主圖或移除上架中商品主圖回 `409 PRIMARY_IMAGE_REQUIRED`；SKU 選配 1 張規格圖）；後端不主動抓取外部 URL（防 SSRF），採靜態檢驗（僅 `https://`、長度、拒絕所有 IP 網址、拒絕帳號密碼與 443 以外埠、`localhost`/`*.localhost`/`*.local`/`*.internal`／控制字元）；前端加 `referrerpolicy` 與破圖 fallback | P1：S3／MinIO Presigned URL 直傳（大小上限如 5MB、`Content-Type` 白名單）＋非同步 Magic Bytes 驗真、轉 WebP、清 EXIF、防圖片炸彈；P2：內容審核／掃毒 |
| `CAT-FR-006` | 前台搜尋可見性、關鍵字與多 SKU 價格區間 | 僅顯示 `ACTIVE` SPU；架上但全數 SKU 缺貨仍可搜到並標示「暫時缺貨」；P0a 關鍵字比對 SPU 標題、品牌、分類名稱與可售 SKU 規格值；多 SKU 顯示 `ACTIVE` SKU 最低～最高價區間（`minPriceMinor`、`maxPriceMinor`，單位：分） | P0b（OpenSearch）：描述全文檢索、中文分詞與容錯 |
| `CAT-FR-007` | 篩選、排序與游標分頁 | 篩選：分類（父分類自動含子分類）、價格區間（`minPriceMinor`～`maxPriceMinor`，下限 > 上限回 `400`）、品牌（P0 僅支援點擊商品卡或詳情頁品牌名稱查看同品牌商品，不提供品牌清單 API）；排序：最新上架（無關鍵字預設）、相關性（有關鍵字預設）、價格由低到高／由高到低（皆依最低可售 SKU 價）；游標分頁預設 20 筆、上限 100 筆（非法或竄改回 `400`） | P1+：銷量／評分排序 |
| `CAT-FR-008` | 搜尋讀模型非同步同步（最終一致性） | `catalog` 異動經 Outbox 事件非同步更新 `search` 讀模型（禁跨 Schema JOIN），P0 目標數秒內同步；PDP 與結帳一律回源讀取 `catalog` 主資料 | P0b：事件同步至 OpenSearch；P1：觸發前台 ISR 快取失效 |
| `CAT-FR-009` | 併發編輯樂觀鎖（`version`） | SPU 與 SKU 更新一律攜帶商品（SPU）版本號（`expectedVersion`；SKU 無獨立版本號），併發衝突回 `409 VERSION_CONFLICT` | — |
| `CAT-FR-010` | 異動審計與高風險操作原因 | 上架／下架／封存、改價、分類變更皆記操作者、時間與前後狀態；下架／封存必填 `reason`（去空白後 5–500 Unicode 字元） | P2：違規強制下架（`SUSPENDED`）同樣必填 `reason` 並留存審計 |

#### 非功能需求（Non-Functional Requirements）

| 需求編號 | 類別 | 核心目標 |
| :--- | :--- | :--- |
| `CAT-NFR-001` | 模組邊界與隔離 | `mercato_catalog` 與 `mercato_search` Schema 嚴格隔離，禁止跨 Schema JOIN／外鍵，由 ArchUnit 與 Spring Modulith 於 CI 把關 |
| `CAT-NFR-002` | 輸入安全與異常邊界 | `%`、`_`、`\`、單引號、emoji 視為一般文字不回 `500`；`\u0000` 等控制字元回 `400`；URL 靜態防護阻擋 XSS 與 SSRF |
| `CAT-NFR-003` | 搜尋效能與引擎平滑切換 | P0b 百萬筆規格搜尋 p95 < 300 ms；P0a（PostgreSQL）切換至 P0b（OpenSearch）時對外 API 契約不變 |
| `CAT-NFR-004` | 錯誤語意一致 | 全面採用 RFC 9457 `application/problem+json`，沿用既有錯誤碼與 `correlationId` |
| `CAT-NFR-005` | 可觀測性與告警 | 對接 Grafana LGTM：`catalog → search` 索引同步失敗／積壓告警、異常大量改價或下架追蹤 |

---

## 二、角色與權限對接（接軌模組一 IAM）

本模組完全對接 [`docs/iam/prd-srs.md`](../iam/prd-srs.md) 的雙 Realm 隔離與資料驅動 RBAC（權限點檢查，不在業務邏輯寫死角色名稱）：

| 角色 | 所屬 Realm / 授權範圍 | 階段狀態 | 本模組操作權限與邊界 |
| :--- | :--- | :--- | :--- |
| **訪客（`GUEST`）／買家（`BUYER`）** | 匿名／`mercato-buyer` | **P0 啟用** | 僅可瀏覽公開分類樹、搜尋與查看 **`ACTIVE` 狀態的 SPU 及其下 `ACTIVE` SKU**；查詢草稿、下架、封存、審核中、違規下架或不存在之商品詳情一律回傳 `404 NOT_FOUND` |
| **平台營運（`OPS_ADMIN`）** | `mercato-staff`（強制 MFA）<br/>`scope_type = PLATFORM` | **P0 啟用**（P0 唯一商品管理角色） | 透過權限點（`catalog:product:read`、`catalog:product:write`、`catalog:product:publish`、`catalog:category:write`）檢視與管理全站分類樹，以及管理 P0 單一固定自營賣家（`seller_id`）的 SPU／SKU 建立、編輯、上下架、改價與封存；P2 另保有全站商品審核（`PENDING_REVIEW`）與違規強制下架（`SUSPENDED`）權限 |
| **賣家擁有者（`SELLER_OWNER`）／營運人員（`SELLER_STAFF`）** | `mercato-buyer`<br/>`scope_type = SELLER`（`scope_id = seller_id`） | **P2 預留** | 僅能檢視與異動歸屬自身 `seller_id` 底下的 SPU／SKU，不可修改全站分類樹，不可存取其他賣家商品（越權存取回 `404 NOT_FOUND`），亦不可自行解除平台施予之 `SUSPENDED` 狀態 |
| **系統服務（`SYSTEM_SERVICE`）** | 內部排程／Service | **P0 啟用** | 執行 Outbox Relay、消費 `mercato.catalog.events.v1` 更新 `mercato_search` 讀模型，以及執行索引全量重建 |

---

## 三、功能需求（FR）與業務規則（A + B + C 節定案）

### `CAT-FR-001`：SPU 與 SKU 兩層商品模型（P0a 實作）

- **需求描述**：系統以「標準商品單元（SPU）」與「最小庫存單位（SKU）」兩層結構管理所有商品，統一多規格與單規格商品的資料表達方式。
- **業務規則**：
  1. **SPU（Standard Product Unit）職責**：管理商品共通資訊，包含商品標題（`title`）、描述（`description`）、所屬分類（`category_id`）、品牌（`brand`）、歸屬賣家（`seller_id`；P0 固定為單一自營賣家 ID）、圖片清單與主圖標記、商品狀態及樂觀鎖版本號（`version`）。
  2. **SKU（Stock Keeping Unit）職責**：管理可實際交易與控管庫存的規格項目，包含規格屬性（key/value 組合）、售價、**必填貨號（`skuCode`，`^[A-Za-z0-9._-]{1,64}$`，同一賣家內不分大小寫唯一，重複回 `409 SKU_CODE_EXISTS`）**、選配規格圖與可售狀態（`ACTIVE` / `INACTIVE`）。**SKU 沒有獨立版本號**，所有 SKU 異動一律共用所屬 SPU 的樂觀鎖版本號（`version`）。
  3. **無單層特例**：即使是單一規格的商品，亦一律採 **1 個 SPU 搭配 1 個 SKU** 建檔，確保購物車、庫存、結帳與搜尋邏輯一致。
  4. **SKU 數量與規格屬性上限**：
     - 單一 SPU 下最多允許 **100 個 SKU**（超過上限拒絕建立並回傳 **`400 INVALID_REQUEST`**）。
     - 單一 SKU 最多允許 **5 組規格屬性（key/value）**（例如 `顏色: 黑色`、`尺寸: L`），超過上限回傳 `400 INVALID_REQUEST`。
  5. **同 SPU 下規格維度一致與組合唯一性**：
     - 同一 SPU 底下所有 SKU（含 `ACTIVE` 與 `INACTIVE`）必須使用**同一組屬性名稱**（順序可不同），不符回傳 **`409 SKU_SPEC_NAMES_MISMATCH`**；僅有 1 個 SKU 時可自由修改屬性名稱，已有兩個以上 SKU 時不可再增加、移除或改名維度（須另建商品）。
     - 同一 SPU 底下的 SKU（含 `ACTIVE` 與 `INACTIVE`），其規格屬性 key/value 組合經正規化（鍵值去空白、順序無關比對）後**不可重複**；若新增或編輯導致重複組合，一律拒絕並回傳 **`409 SKU_SPEC_DUPLICATE`**。

### `CAT-FR-002`：商品與 SKU 生命週期（狀態機）（P0a 實作；P2 預留審核與違規下架）

- **需求描述**：明確規範 SPU 與 SKU 的合法狀態轉換與上架防呆條件，防止前台出現無可售規格的幽靈商品或遺失歷史交易參照。
- **業務規則**：
  1. **SPU 狀態機（P0）**：
     - `DRAFT`（草稿）→ `ACTIVE`（上架中）
     - `ACTIVE`（上架中）↔ `INACTIVE`（已下架）
     - `DRAFT` / `ACTIVE` / `INACTIVE` → `ARCHIVED`（已封存，**終態**，進入後不可再上架、不可修改內容／價格／SKU、不可轉回其他狀態，**再次封存亦回 `409 INVALID_STATUS_TRANSITION`**；**唯一例外是變更所屬分類**，新分類須為葉節點並照常帶 `expectedVersion` 與寫入審計）
     - 未定義於狀態機中的轉換一律拒絕並回傳 `409 INVALID_STATUS_TRANSITION`。
  2. **SPU 狀態機（P2 預留）**：
     - `PENDING_REVIEW`（待審核）：第三方賣家送審後進入此狀態；平台 `OPS_ADMIN` 核准轉為 `ACTIVE`，退回則轉回 `DRAFT`。
     - `SUSPENDED`（違規強制下架）：由平台 `OPS_ADMIN` 強制觸發並必填原因；賣家無權自行重新上架，須由平台營運審核解除或直接轉為 `ARCHIVED`。
  3. **SKU 狀態機**：僅包含 `ACTIVE`（可售）↔ `INACTIVE`（停售）兩種狀態。
  4. **上架門檻與最後一個 `ACTIVE` SKU 防呆**：
     - **上架門檻**：SPU 轉換至 `ACTIVE` 時，底下必須至少存在 **1 個 `ACTIVE` SKU**（否則回傳 **`409 NO_ACTIVE_SKU`**），且須具備 **1 張主圖**（否則回傳 **`409 PRIMARY_IMAGE_REQUIRED`**）。
     - **最後一個 `ACTIVE` SKU 保護**：當 SPU 處於 `ACTIVE` 狀態時，**禁止將其底下最後一個 `ACTIVE` SKU 停售（轉為 `INACTIVE`）**，須拒絕操作並回傳 **`409 LAST_ACTIVE_SKU`**（提示操作者須先將 SPU 下架為 `INACTIVE`，或先啟用其他 SKU）。
  5. **禁止物理刪除（No Hard Delete）**：系統**不提供任何商品（SPU）或 SKU 的物理刪除 API**；即使是**未曾上架過的草稿（`DRAFT`）**，亦只能轉為終態 `ARCHIVED`，以確保歷史訂單、退換貨、財務對帳與審計軌跡的資料完整性。

### `CAT-FR-003`：價格與幣別規則（P0a 實作）

- **需求描述**：規範 P0 商品定價格式與改價影響範圍，維持價格邏輯單純與交易一致性。
- **業務規則**：
  1. **幣別、金額單位與範圍**：P0 僅支援新台幣（`TWD`），業務售價須為**正整數元，範圍為 1 元至 1 億元**（設定單價上限 1 億元以避免金額加總超出前端可精確表示的整數範圍）。資料庫、事件與 API 一律以最小貨幣單位「分」（`*Minor`）儲存與傳遞：範圍為 **`100` 至 `10,000,000,000` 分**，且須為 **`100` 的倍數**（換算成元僅於前端畫面進行）；不接受 0、負數、非 100 倍數或超界金額，違者回傳 `400 INVALID_REQUEST`。
  2. **單一基礎售價**：本模組僅維護 SKU 單一基礎售價，不於商品或 SKU 表內嵌活動價、折價券或階梯折扣規則（促銷模組留待 P1 末／P2 獨立建置）。
  3. **改價不溯及既往**：SKU 改價僅對**改價後新發起的結帳**生效；所有已成立訂單保留下單當下之價格快照，絕不受後續商品改價影響。

### `CAT-FR-004`：商品分類樹（最多 3 層）（P0a 實作；多分類／標籤留 P1）

- **需求描述**：提供結構化的全站商品分類樹，支援前台分類導覽與篩選，並透過結構約束避免商品掛載混亂。
- **業務規則**：
  1. **深度上限 3 層**：分類樹由 `OPS_ADMIN` 維護，層級深度上限為 **3 層**（第 1 層根分類 → 第 2 層中分類 → 第 3 層子分類）；嘗試建立第 4 層分類一律回傳 **`400 INVALID_REQUEST`**。不強迫每個分支皆須建滿 3 層，任何無子分類的節點即為葉節點。
  2. **同層名稱唯一**：同一父分類底下的分類名稱經正規化後**不可重複，包含根層（第 1 層）**；重複建立或更名一律回傳 **`409 CATEGORY_NAME_EXISTS`**。
  3. **僅葉節點可掛載商品**：SPU 僅能指定**無子分類的葉節點**作為其所屬分類。
  4. **父子與商品互斥防呆**：
     - 禁止將商品掛載至已有子分類的父節點（回傳 **`409 CATEGORY_NOT_LEAF`**）。
     - 禁止在已掛載商品的葉節點下新增子分類（須先將既有商品移轉至其他分類，違者回傳 **`409 CATEGORY_HAS_PRODUCTS`**）。
  5. **刪除保護**：禁止刪除底下仍有子分類（回傳 **`409 CATEGORY_HAS_CHILDREN`**），或仍有關聯商品（包含草稿、下架或已封存商品，回傳 **`409 CATEGORY_HAS_PRODUCTS`**）的分類節點；已封存商品可透過變更分類（見 `CAT-FR-002`）移出後再刪除或細分該分類。
  6. **P0 單分類限制與 P1 預留**：P0 一個 SPU 僅對應 **1 個葉節點分類**；單商品跨多分類掛載與自由標籤（Tag）功能延至 **P1** 實作。

### `CAT-FR-005`：商品圖片管理與檢驗機制（P0a 靜態 URL；P1 直傳驗真轉檔；P2 審核掃毒）

- **需求描述**：提供安全且可演進的商品圖片管理機制，於 P0 兼顧開發效率與 SSRF／XSS 防護，並預留 P1 對象儲存直傳與媒體消毒規格。
- **業務規則**：
  1. **P0 圖片數量與主圖規則**：
     - 後台 API 接受外部圖片 URL 清單：單一 SPU 最多 **10 張圖片**，非空圖片清單必須明確指定剛好 **1 張主圖**（供列表卡片與搜尋結果呈現）；超過 10 張或非空清單主圖數量不為 1 時回傳 `400 INVALID_REQUEST`。
     - **上架與上架中主圖保護**：SPU 上架時若缺少主圖，回傳 **`409 PRIMARY_IMAGE_REQUIRED`**；**上架中（`ACTIVE`）的商品禁止移除主圖**（回傳 **`409 PRIMARY_IMAGE_REQUIRED`**，須先下架）。
     - 單一 SKU 選配 **1 張規格圖**（未設定時前台可回退顯示 SPU 主圖）。
  2. **P0 禁止後端抓取（防 SSRF）與靜態檢驗**：
     - 後端**嚴禁主動對使用者提交的外部圖片 URL 發起任何 HTTP/HTTPS 連線或抓取請求**（不發 `GET`/`HEAD` 探測、不下載縮圖），從源頭杜絕 SSRF 漏洞。
     - 後端僅執行**嚴格靜態字串與 URI 檢驗**，不符者一律回傳 `400 INVALID_REQUEST`：
       - 協定、帳密與埠白名單：僅允許 `https://`（嚴格拒絕 `http://`、`javascript:`、`data:`、`file:` 等）；**拒絕任何帳號密碼（userinfo）與 443 以外的埠**。
       - 長度上限：單一 URL 上限 2,048 字元且不可為空白。
       - 格式與字元安全：須通過標準 URI 解析，禁止包含 `\u0000` 等控制字元、空白、換行符號或反斜線。
       - 禁止所有 IP 網址與內部主機：**所有 IP 位址（IPv4／IPv6 含十六進位、十進位等各種寫法）一律拒絕**；主機僅允許英數、連字號與句點（中文網域先轉 punycode），至少兩段、每段 1–63 字元、**最後一段必須以英文字母開頭**、結尾不可有句點；並明確阻擋 `localhost`、`*.localhost`、`*.local`、`*.internal`。
  3. **前端安全呈現**：前台與後台渲染外部圖片時，須加上 `referrerpolicy="no-referrer"`（防止洩漏後台／買家來源路徑），並實作破圖（`onerror`）fallback 預設佔位圖。
  4. **P1 預留規格（S3／MinIO 直傳與非同步媒體消毒）**：
     - 由後端核發限時、限大小（例如上限 5 MB）與限 `Content-Type` 白名單（`image/jpeg`、`image/png`、`image/webp`）之 **Presigned URL**，由前端直接上傳至物件儲存暫存區。
     - 非同步影像處理管線接手：檢查檔案 **Magic Bytes** 驗證真實格式、套用最大像素與記憶體限制防範 **圖片炸彈（Decompression Bomb）**、重新編碼輸出為 **WebP** 並徹底剝離 **EXIF**（含 GPS 座標等隱私資訊），通過後方發佈至公開 CDN 區並寫回商品圖片參照。
  5. **P2 預留**：於非同步管線串接圖片內容審核（不當內容偵測）與惡意軟體掃毒。

### `CAT-FR-006`：前台搜尋可見性、關鍵字與多 SKU 價格區間（P0a 實作；P0b 升級 OpenSearch）

- **需求描述**：定義買家與訪客於前台搜尋與商品列表所能見的商品範圍、缺貨標示、關鍵字比對維度與多規格價格呈現方式。
- **業務規則**：
  1. **可見性邊界**：前台搜尋與商品清單僅回傳狀態為 **`ACTIVE` 的 SPU**；`DRAFT`、`INACTIVE`、`ARCHIVED`（及 P2 的 `PENDING_REVIEW`、`SUSPENDED`）一律不可見。
  2. **架上缺貨不隱藏**：若 `ACTIVE` SPU 底下所有 `ACTIVE` SKU 目前庫存皆為 0，該商品**仍可於前台搜尋與瀏覽到，並於列表與詳情標示「暫時缺貨」**，不因暫時缺貨而自動下架或隱藏。
  3. **關鍵字比對範圍**：
     - **P0a（PostgreSQL）**：關鍵字比對 **SPU 標題、品牌（`brand`）、分類名稱（含上層）與可售（`ACTIVE`）SKU 的規格值**；不分大小寫、空白分詞、全部符合。
     - **P0b（OpenSearch）**：擴充支援 SPU 描述全文檢索、中文分詞與拼寫容錯／模糊比對。
  4. **多 SKU 價格區間**：搜尋結果與商品列表卡片針對多 SKU 商品，須彙算其下所有 **`ACTIVE` SKU** 的價格，回傳最低價（`minPriceMinor`）與最高價（`maxPriceMinor`，單位：分）作為價格區間呈現（`INACTIVE` SKU 不納入計算；若最低價等於最高價則呈現單一價格）。

### `CAT-FR-007`：篩選、排序與游標分頁（P0a 實作；銷量／評分排序留 P1+）

- **需求描述**：支援前台多條件組合篩選、明確的預設排序策略，以及穩定的游標分頁機制。
- **業務規則**：
  1. **篩選條件（可自由組合）**：
     - **分類篩選（`categoryId`）**：指定父分類（第 1 層或第 2 層）時，**自動涵蓋其底下所有層級子分類的商品**；指定不存在的分類回傳空清單（或依 SA/SD 統一規範）。
     - **價格區間（`minPriceMinor` ～ `maxPriceMinor`，單位：分，含上下限）**：只要商品底下**任一 `ACTIVE` SKU** 售價落於區間內即符合條件；若 **`minPriceMinor > maxPriceMinor`** 或任一值為負數，一律回傳 **`400 INVALID_REQUEST`**。
     - **品牌篩選（`brand`）**：支援依商品品牌正規化後完整比對篩選（一次一個）。**（B1 業主決議）P0 品牌篩選僅支援點擊商品卡或商品詳情頁的品牌名稱以檢視同品牌商品，P0 不提供品牌清單查詢 API**（後續有需要再另行評估新增）。
  2. **排序策略**：
     - **最新上架（`NEWEST`）**：**無關鍵字時之預設排序**（依商品最近一次上架時間降冪）。
     - **相關性（`RELEVANCE`）**：**有關鍵字時之預設排序**。
     - **價格由低到高（`PRICE_ASC`）**：依商品底下**最低可售（`ACTIVE`）SKU 價格**升冪。
     - **價格由高到低（`PRICE_DESC`）**：同樣依商品底下**最低可售（`ACTIVE`）SKU 價格**降冪（與 `PRICE_ASC` 基準一致；所有排序同值時須以穩定次鍵 `productId` 決勝，確保分頁順序一致）。
     - **銷量／評分排序**：留待 **P1+** 串接訂單與評價資料後實作。
  3. **游標分頁（Cursor Pagination）**：
     - 統一採游標分頁（不使用深分頁 `OFFSET`），分頁大小參數 `size` 預設為 **20 筆**、上限為 **100 筆**。
     - 若 `size <= 0`、`size > 100`，或傳入格式非法、遭竄改、與當前查詢條件／排序不匹配的 `cursor`，一律回傳 **`400 INVALID_REQUEST`**（不靜默修正為預設值）。

### `CAT-FR-008`：搜尋讀模型非同步同步（最終一致性）（P0a 實作）

- **需求描述**：透過事件驅動架構解耦商品寫入（`catalog`）與搜尋讀取（`search`），兼顧寫入效能、模組隔離與交易強一致性。
- **業務規則**：
  1. **Outbox 非同步同步**：`catalog` 執行商品上架、下架、改價、編輯或封存時，須在同一資料庫交易中寫入業務資料與 Outbox 事件（Topic：`mercato.catalog.events.v1`，Partition Key：`productId`），由 Outbox Relay 非同步投遞給 `search` 消費者更新 `mercato_search` 讀模型。
  2. **最終一致性目標**：正常運作情況下，P0 目標於 **數秒內（例如 ≤ 5 秒）** 完成 `search` 讀模型同步；`search` 消費端透過 Inbox 去重與 `aggregateVersion` 比較，確保事件重複或亂序到達時不以舊資料覆蓋新資料。
  3. **PDP 與結帳強制回源**：**商品詳情頁（PDP）與購物車／結帳流程一律直接呼叫 `catalog` 公開 API 讀取主資料**，不依賴 `search` 讀模型，確保商品下架或改價於詳情頁與結帳當下 **0 秒即時生效**，避免索引短暫延遲造成錯價或誤下單。
  4. **索引全量重建**：系統須提供可中斷重跑之索引全量重建機制（透過 `catalog` 公開 API 分批讀取），重建期間前台搜尋仍可正常提供服務。

### `CAT-FR-009`：併發編輯樂觀鎖（`version`）（P0a 實作）

- **需求描述**：防止多位營運人員、多瀏覽器分頁、批次匯入作業或平台違規下架同時異動同一商品時發生遺失更新（Lost Update）。
- **業務規則**：
  1. **強制版本檢核**：SKU 沒有獨立版本號；所有更新 SPU 或 SKU 之寫入 API（包含編輯基本資料、改價、上下架、封存與規格變更）均須於請求中攜帶目前已知的**商品（SPU）版本號（`expectedVersion`）**。
  2. **衝突拒絕**：資料庫更新條件須比對版本號；若版本不符，拒絕本次寫入、不產生審計成功紀錄與 Outbox 事件，並回傳 **`409 VERSION_CONFLICT`**，由呼叫端重新取得最新資料後再決定是否重試。

### `CAT-FR-010`：異動審計與高風險操作原因（P0a 實作）

- **需求描述**：對商品目錄的關鍵管理操作留下完整、不可竄改的審計軌跡，確保定價錯誤、誤下架或惡意操作皆可追溯問責。
- **業務規則**：
  1. **必記審計操作清單**：
     - SPU 上架（`ACTIVE`）、下架（`INACTIVE`）、封存（`ARCHIVED`）
     - SKU 改價與停售／恢復可售
     - 商品分類變更與分類樹結構異動（新增／編輯／刪除）
     - （P2）商品審核核准／退回（`PENDING_REVIEW`）與平台違規強制下架（`SUSPENDED`）
  2. **審計欄位與原子性**：每次管理寫入成功時，於同一資料庫交易寫入操作者（`actor_id`、`actor_realm`）、UTC 時間、動作類型、目標對象（SPU／SKU／分類 ID）、異動前後狀態快照（`before_state`、`after_state`）、操作原因（`reason`）與 `correlationId`；受拒的後台寫入操作亦依模組一 IAM 規範留存審計。
  3. **高風險操作必填原因（`reason`）**：
     - 執行 **下架（`INACTIVE`）、封存（`ARCHIVED`）**，以及 P2 的 **違規強制下架（`SUSPENDED`）** 時，請求**必須**提供 `reason`。
     - 驗證規則完全對齊模組一 IAM：先去除前後空白（trim），驗證長度介於 **5 至 500 Unicode 字元（含）**；未提供、全空白、少於 5 字元或超過 500 字元者，一律回傳 **`400 INVALID_REQUEST`**，**嚴禁靜默截斷**。

---

## 四、非功能需求（NFR）

### `CAT-NFR-001`：模組邊界與隔離

1. **Schema-per-Module 硬隔離**：`catalog` 獨佔 `mercato_catalog`，`search` 獨佔 `mercato_search`；嚴禁跨 Schema 建立外鍵、視圖（View）或跨 Schema `JOIN`。
2. **跨模組通訊限制**：`search` 僅可透過 `mercato.catalog.events.v1` 事件與 `catalog` 公開 API（如全量重建分批讀取）取得商品資料；`cart`、`ordering`、`inventory` 亦僅透過 `catalog` 公開介面查詢商品與規格資訊。
3. **CI 自動守門**：所有跨模組依賴規範由 `arch-tests/`（ArchUnit＋Spring Modulith）於 CI 自動驗證，違規即阻斷建置。

### `CAT-NFR-002`：輸入安全與異常邊界

1. **搜尋特殊字元安全**：關鍵字、品牌或商品名稱中包含 `%`、`_`、`\`、單引號（`'`）、雙引號、標點符號或 emoji 時，一律視為一般文字安全處理（禁止直接拼接 SQL 或誤觸發 `LIKE` 萬用字元），**絕不回傳 `500 INTERNAL_ERROR`**。
2. **非法控制字元與編碼攔截**：任何輸入欄位或查詢參數包含 `\u0000`（NUL）等非法控制字元，或無法正確 URL 解碼之參數（如 `%zz`），一律回傳 **`400 INVALID_REQUEST`**。
3. **圖片 URL 靜態安全防護**：嚴格執行 `https://` 白名單、禁止 `javascript:`／`data:` XSS 向量，拒絕所有 IP 網址、帳號密碼與 443 以外的埠，並阻擋 `localhost`／`*.localhost`／`*.local`／`*.internal` 與結尾句點，且後端不發起外部抓取連線。

### `CAT-NFR-003`：搜尋效能與 P0a → P0b（OpenSearch）平滑切換

1. **效能目標**：對齊 `mercato.md` 第十節，P0b 在 100 萬筆商品規格資料量下，前台搜尋 API 達成 **p95 < 300 ms**（須於壓測報告註明硬體規格與資料分佈）。
2. **API 契約穩定性**：由 P0a（PostgreSQL 索引）升級切換至 P0b（OpenSearch）時，對外搜尋 API 之端點路徑、查詢參數（`keyword`、`categoryId`、`brand`、`minPriceMinor`、`maxPriceMinor`、`sort`、`size`、`cursor`）、錯誤語意與回應欄位結構**維持完全相容**，前端與呼叫端無須修改整合邏輯。

### `CAT-NFR-004`：錯誤語意一致

所有 `catalog` 與 `search` API 錯誤回應一律遵循 RFC 9457 `application/problem+json`，附帶 `code` 與 `correlationId`，並沿用 `mercato.md` 既有錯誤碼體系：
- 輸入驗證失敗（參數超界、`minPriceMinor > maxPriceMinor`、第 4 層分類、第 101 個 SKU、超過 5 組屬性、非法／竄改 `cursor`、非法 URL、控制字元、`reason` 不符 5–500 Unicode 字元）：`400 INVALID_REQUEST`
- 未登入或 Token 無效：`401 UNAUTHENTICATED`
- 權限點不足或跨 Realm 存取：`403 FORBIDDEN`（帳號停權／停用為 `403 ACCOUNT_NOT_ACTIVE`）
- 商品／分類不存在、非 `ACTIVE` 前台存取，或 P2 跨賣家存取：`404 NOT_FOUND`
- 樂觀鎖版本衝突：`409 VERSION_CONFLICT`
- 非法狀態轉換或異動／再次封存已封存商品：`409 INVALID_STATUS_TRANSITION`
- 目錄業務規則衝突（均採用 [`docs/design/catalog-search.md` §6.5](../design/catalog-search.md#65-錯誤碼) 註冊之專屬 `409` 業務錯誤碼）：
  - `409 SKU_SPEC_NAMES_MISMATCH`（屬性名稱與同商品其他 SKU 不一致）
  - `409 SKU_SPEC_DUPLICATE`（同商品已有相同規格組合）
  - `409 SKU_CODE_EXISTS`（同賣家已有相同貨號）
  - `409 NO_ACTIVE_SKU`（上架時沒有可售 SKU）
  - `409 PRIMARY_IMAGE_REQUIRED`（上架時沒有主圖，或移除上架中商品的主圖）
  - `409 LAST_ACTIVE_SKU`（停售上架中商品的最後一個可售 SKU）
  - `409 CATEGORY_NOT_LEAF`（商品掛載至有子分類的分類）
  - `409 CATEGORY_HAS_CHILDREN`（刪除有子分類的分類）
  - `409 CATEGORY_HAS_PRODUCTS`（在有商品的分類新增子分類，或刪除有商品的分類）
  - `409 CATEGORY_NAME_EXISTS`（同層已有同名分類）

### `CAT-NFR-005`：可觀測性與告警（對接 DevOps）

所有關鍵指標與結構化日誌須接入 OpenTelemetry 與 Grafana LGTM（Prometheus / Mimir、Loki、Tempo），並以 `correlationId`、`traceparent`、`productId` 串聯追蹤：

| 告警類別 | 監控訊號／關注維度 | 維運目的與建議方向（由 Ops 基線細化門檻） |
| :--- | :--- | :--- |
| **`catalog → search` 索引同步失敗** | Outbox 事件轉 `FAILED`（`mercato_outbox_failed_total`）與消費者 `ERROR` 日誌 | 即時發現格式異常或不可重試事件阻擋單一商品後續同步，並走人工修復／重送流程 |
| **`catalog → search` 同步積壓與延遲** | `mercato.catalog.events.v1` 待處理筆數與最舊未同步事件延遲秒數 | 偵測 Relay 或 `search` 消費者停擺／寫入瓶頸，確保維持數秒內最終一致性目標 |
| **異常大量改價或下架追蹤** | 單位時間內改價次數、大幅降價比例、批次下架／封存（及 P2 強制下架）筆數指標 | 早期發現營運誤操作、批次腳本異常或管理員帳號遭濫用，降低大面積錯價或商品消失風險 |
| **搜尋服務健康與延遲** | 搜尋 API `5xx` 錯誤率與 p95 延遲 | 監控查詢計畫退化（P0a）或 OpenSearch 叢集異常（P0b） |

---

## 五、UML 圖表（Mermaid）

### 5.1 Use Case 圖：角色與系統邊界

```mermaid
flowchart LR
    %% 外部與前台角色
    subgraph EXT["前台與賣家端角色"]
        GUEST_BUYER(["訪客 Guest / 買家 Buyer<br/>(P0 · 公開讀取)"])
        SELLER(["賣家擁有者 / 營運人員<br/>(P2 預留 · scope: SELLER)"])
    end

    %% 內部平台角色
    subgraph INT["平台管理角色（mercato-staff）"]
        OPS(["平台營運 Ops Admin<br/>(P0 唯一商品管理角色)"])
    end

    %% 系統非人類角色
    subgraph SYS["系統角色"]
        INDEXER(["System: Outbox Search Indexer<br/>(P0 · 非同步消費)"])
    end

    %% 系統邊界
    subgraph BOUNDARY["模組二：商品目錄與搜尋（catalog + search）"]
        UC_CAT_VIEW(("瀏覽分類樹<br/>[CAT-FR-004]"))
        UC_SEARCH(("搜尋、篩選、排序與游標分頁<br/>[CAT-FR-006, 007]"))
        UC_PDP(("檢視商品詳情 PDP<br/>(回源讀 catalog)<br/>[CAT-FR-008]"))

        UC_CAT_MGMT(("維護 3 層分類樹<br/>[CAT-FR-004]"))
        UC_PROD_MGMT(("管理自營 SPU / SKU<br/>建立、編輯、改價、圖片 URL<br/>[CAT-FR-001, 003, 005, 009]"))
        UC_LIFECYCLE(("商品上下架與封存<br/>(含 reason 審計)<br/>[CAT-FR-002, 010]"))

        UC_SELLER_PROD(("管理自有店鋪 SPU / SKU<br/>與送審 PENDING_REVIEW<br/>[P2 預留]"))
        UC_MODERATION(("全站商品審核與<br/>違規強制下架 SUSPENDED<br/>[P2 預留]"))

        UC_SYNC(("消費 Outbox 事件<br/>更新 search 讀模型 / 重建索引<br/>[CAT-FR-008]"))
    end

    %% 關聯連線
    GUEST_BUYER --> UC_CAT_VIEW
    GUEST_BUYER --> UC_SEARCH
    GUEST_BUYER --> UC_PDP

    OPS --> UC_CAT_MGMT
    OPS --> UC_PROD_MGMT
    OPS --> UC_LIFECYCLE
    OPS -. "P2 啟用" .-> UC_MODERATION

    SELLER -. "P2 啟用" .-> UC_SELLER_PROD

    INDEXER --> UC_SYNC
```

### 5.2 State Diagram：SPU 與 SKU 狀態機

#### 5.2.1 SPU 狀態機（含 P0 與 P2 預留狀態）

```mermaid
stateDiagram-v2
    [*] --> DRAFT : 建立 SPU

    DRAFT --> ACTIVE : 上架 [P0：至少 1 個 ACTIVE SKU 且有主圖]
    DRAFT --> ARCHIVED : 封存 [必填 reason，5-500 字元]

    ACTIVE --> INACTIVE : 下架 [必填 reason，5-500 字元]
    INACTIVE --> ACTIVE : 重新上架 [至少 1 個 ACTIVE SKU 且有主圖]

    ACTIVE --> ARCHIVED : 封存 [必填 reason，5-500 字元]
    INACTIVE --> ARCHIVED : 封存 [必填 reason，5-500 字元]

    %% P2 預留狀態轉換
    DRAFT --> PENDING_REVIEW : [P2] 賣家送審
    PENDING_REVIEW --> ACTIVE : [P2] 平台核准 [至少 1 個 ACTIVE SKU 且有主圖]
    PENDING_REVIEW --> DRAFT : [P2] 平台退回修改

    ACTIVE --> SUSPENDED : [P2] 平台違規強制下架 [必填 reason]
    INACTIVE --> SUSPENDED : [P2] 平台違規強制下架 [必填 reason]
    SUSPENDED --> INACTIVE : [P2] 平台解封（賣家不可自行上架）
    SUSPENDED --> ARCHIVED : [P2] 平台封存 [必填 reason]

    ARCHIVED --> [*] : 終態（不可逆、再次封存回 409、僅允許變更分類；無任何刪除 API）
```

#### 5.2.2 SKU 狀態機（含「最後一個 `ACTIVE` SKU」防呆條件）

```mermaid
stateDiagram-v2
    [*] --> ACTIVE : 新增 SKU（預設可售）
    [*] --> INACTIVE : 新增 SKU（暫不開售）

    ACTIVE --> INACTIVE : 停售 [所屬 SPU 非 ACTIVE，或尚有其他 ACTIVE SKU；否則回 409 LAST_ACTIVE_SKU]
    INACTIVE --> ACTIVE : 恢復可售

    note right of ACTIVE
        防呆規則 [CAT-FR-002]：
        當所屬 SPU 為 ACTIVE 且此 SKU 為
        最後一個 ACTIVE SKU 時，禁止轉為 INACTIVE（回 409 LAST_ACTIVE_SKU），
        須先將 SPU 下架為 INACTIVE。
    end note
```

### 5.3 Activity Diagram：商品異動、樂觀鎖、Outbox 同步與前台讀取流程

```mermaid
flowchart TD
    START(["開始：OPS_ADMIN 發起商品上架 / 改價 / 下架 / 封存"]) --> AUTH{"權限點與請求驗證<br/>(格式 / 圖片 URL / 價格 1 元–1 億元)"}
    AUTH -- "失敗" --> ERR_400_403["回傳 400 INVALID_REQUEST<br/>或 403 FORBIDDEN"]
    ERR_400_403 --> END_STOP(["結束"])

    AUTH -- "通過" --> NEED_REASON{"是否為下架 / 封存 /<br/>P2 強制下架？"}
    NEED_REASON -- "是" --> CHK_REASON{"reason 經 trim 後為<br/>5–500 Unicode 字元？"}
    CHK_REASON -- "否" --> ERR_REASON["回傳 400 INVALID_REQUEST<br/>(嚴禁靜默截斷)"]
    ERR_REASON --> END_STOP
    CHK_REASON -- "是" --> TX_START
    NEED_REASON -- "否" --> TX_START

    TX_START["開啟資料庫交易（mercato_catalog）並鎖定資源：<br/>1. 檢查目標存在（404）<br/>2. 檢查是否已封存（僅放行純改分類，否則 409 INVALID_STATUS_TRANSITION）"] --> OPT_LOCK{"3. 樂觀鎖比對<br/>expectedVersion == 商品 DB version？"}
    OPT_LOCK -- "不符" --> ERR_409["回滾交易（獨立交易寫 DENIED 審計）<br/>回傳 409 VERSION_CONFLICT"]
    ERR_409 --> END_STOP

    OPT_LOCK -- "相符" --> BIZ_CHK{"4. 檢查業務規則<br/>(狀態機 / 上架門檻 / 最後一個 ACTIVE SKU / 規格與貨號唯一)"}
    BIZ_CHK -- "不符" --> ERR_BIZ["回滾交易（獨立交易寫 DENIED 審計）<br/>回傳對應 409 專屬錯誤碼"]
    ERR_BIZ --> END_STOP

    BIZ_CHK -- "通過" --> WRITE_DB["1. 更新 SPU / SKU 資料並遞增商品 version<br/>2. 寫入異動審計紀錄（actor / before / after / reason）<br/>3. 寫入 Outbox 事件（mercato.catalog.events.v1）"]
    WRITE_DB --> COMMIT["提交資料庫交易<br/>回傳 200 / 204 成功"]

    %% 非同步讀模型更新分支與前台讀取分支
    COMMIT --> RELAY["Outbox Relay 非同步投遞事件<br/>(依 productId 維持分區順序)"]
    RELAY --> INBOX{"search 消費端：<br/>Inbox 去重與 aggregateVersion 較新？"}
    INBOX -- "重複或較舊事件" --> SKIP_EVT["冪等略過，標記事件完成"]
    SKIP_EVT --> END_SYNC(["同步結束"])

    INBOX -- "較新版本" --> UPD_IDX["更新 mercato_search 讀模型<br/>(計算可見性、關鍵字索引、ACTIVE SKU 價格區間)"]
    UPD_IDX --> SYNC_OK{"索引更新成功？"}
    SYNC_OK -- "否" --> RETRY["重試退避；超過上限或不可重試<br/>轉 FAILED 並觸發告警 [CAT-NFR-005]"]
    SYNC_OK -- "是" --> READY_SEARCH["P0 數秒內生效於前台搜尋<br/>(GET /api/v1/search/products)"]

    %% 前台讀取對照
    COMMIT --> PDP_FLOW["買家瀏覽 PDP 或發起結帳：<br/>直接回源呼叫 catalog 公開 API<br/>(下架與改價 0 秒即時生效，避免錯價)"]
    READY_SEARCH --> END_DONE(["結束"])
    PDP_FLOW --> END_DONE
```

---

## 六、既有文件差異清單（已於 SA／SD 階段定案收斂）

以下 5 項差異已由架構師 Henry 於 [`docs/design/catalog-search.md`](../design/catalog-search.md) 與 [`ADR-0011`](../adr/ADR-0011-product-aggregate-boundary.md) 完成收斂並定案，本文件已同步對齊：

| # | 差異項目 | 新 PRD（本文件定案） | 既有初版文件／現況 | SA／SD 定案結果 |
| :---: | :--- | :--- | :--- | :--- |
| **1** | **`seller_id` 歸屬層級** | `seller_id` 置於 **SPU** 層（單一 SPU 歸屬單一賣家，旗下所有 SKU 繼承同賣家） | `seller_id` 置於 **SKU** 層 | **已定案**：`seller_id` 歸屬 `product`，`sku` 留受複合外鍵保護的副本；`catalog.api` 對外契約相容 |
| **2** | **SPU 狀態命名與完整度** | 採 `DRAFT` / `ACTIVE` / `INACTIVE` / `ARCHIVED`（終態），並預留 P2 `PENDING_REVIEW` / `SUSPENDED` | 程式與資料庫早已是 `DRAFT` / `ACTIVE` / `INACTIVE`，只缺 `ARCHIVED` | **已定案**：資料庫 CHECK 與 Enum 補齊 `ARCHIVED`；`PENDING_REVIEW`、`SUSPENDED` 留 P2 |
| **3** | **上架門檻與最後一個 `ACTIVE` SKU 防呆** | SPU 轉 `ACTIVE` 須至少 1 個 `ACTIVE` SKU 與主圖；`ACTIVE` SPU 禁止停售最後一個 `ACTIVE` SKU（回 `409 LAST_ACTIVE_SKU`） | 允許無上架 SKU 之商品存在，並於買家端與索引「視同下架」 | **已定案**：鎖定商品後獨立 SQL 計數把關，並保留無 `ACTIVE` SKU 不顯示的讀取保護以相容既有資料 |
| **4** | **價格儲存單位** | 業務需求為 **TWD 正整數元（1 元至 1 億元）** | 底層以最小貨幣單位「分」（`*Minor`，TWD 須為 100 的倍數）儲存以預留多幣別 | **已定案**：資料庫、事件與 API 全部以「分」為單位（`priceMinor`、`minPriceMinor`、`maxPriceMinor`，範圍 `100`–`10,000,000,000` 且須為 100 的倍數），換算成元僅於前端畫面進行 |
| **5** | **SPU `brand` 與 SKU 規格屬性補齊** | 新增 SPU `brand`、圖片清單（最多 10 張＋主圖）、SKU 規格屬性（最多 5 組、同商品屬性名稱一致且組合唯一）、必填貨號與選配規格圖 | 僅有簡化商品名稱、描述與單一 SKU 規格名稱欄位，無 `brand`、圖片與結構化規格屬性 | **已定案**：完整納入 `mercato_catalog` 與 `mercato_search` Schema；關鍵字比對標題、品牌、分類名稱與可售 SKU 規格值 |

---

## 七、驗收標準與交棒清單

### 7.1 功能驗收標準（對應 `CAT-FR-001` ～ `CAT-FR-010`）

| 需求編號 | 驗收標準（Acceptance Criteria） |
| :--- | :--- |
| `CAT-FR-001` | 1. 單規格商品可正常以 1 SPU + 1 SKU 建立；SPU 包含標題、描述、分類、品牌、`seller_id`、圖片與狀態，SKU 包含規格屬性、售價、必填貨號（`skuCode`）與可售狀態；SKU 無獨立版本號，共用商品 `version`。<br/>2. 單一 SPU 建立第 101 個 SKU 或單一 SKU 帶入第 6 組規格屬性時回傳 `400 INVALID_REQUEST`。<br/>3. 同賣家貨號重複（不分大小寫）回傳 `409 SKU_CODE_EXISTS`；同 SPU 下屬性名稱與既有 SKU 不一致（或 ≥ 2 個 SKU 時增減／改名維度）回傳 `409 SKU_SPEC_NAMES_MISMATCH`；同 SPU 下規格 key/value 組合重複（不論順序）回傳 `409 SKU_SPEC_DUPLICATE`。 |
| `CAT-FR-002` | 1. SPU 合法轉換（`DRAFT → ACTIVE`、`ACTIVE ↔ INACTIVE`、`→ ARCHIVED`）成功；對 `ARCHIVED` SPU 嘗試重新上架、修改內容／價格／SKU 或再次封存一律回傳 `409 INVALID_STATUS_TRANSITION`，唯獨變更至另一葉節點分類可成功。<br/>2. 無任何 `ACTIVE` SKU 之 SPU 嘗試轉為 `ACTIVE` 回傳 `409 NO_ACTIVE_SKU`；無主圖嘗試轉為 `ACTIVE` 回傳 `409 PRIMARY_IMAGE_REQUIRED`。<br/>3. `ACTIVE` SPU 僅剩 1 個 `ACTIVE` SKU 時，嘗試將該 SKU 轉為 `INACTIVE` 回傳 `409 LAST_ACTIVE_SKU`；先將 SPU 下架為 `INACTIVE` 後，即可停售該 SKU。<br/>4. 任何商品與 SKU（含未上架過之草稿）皆無物理刪除途徑，僅可下架或封存。 |
| `CAT-FR-003` | 1. TWD 售價 ≤ 0、超過 1 億元（`10,000,000,000` 分）、非 100 的倍數或非 TWD 幣別回傳 `400 INVALID_REQUEST`；`100` 至 `10,000,000,000` 分且為 100 的倍數可正常寫入。<br/>2. SKU 改價後，已成立訂單的明細單價與總金額維持歷史快照不變；新發起結帳套用最新價格。 |
| `CAT-FR-004` | 1. `OPS_ADMIN` 可建立第 1～3 層分類，嘗試建立第 4 層分類回傳 `400 INVALID_REQUEST`；不強迫所有分支建滿 3 層。<br/>2. 同層（含根層）建立或更名出重複名稱回傳 `409 CATEGORY_NAME_EXISTS`。<br/>3. 僅葉節點可掛載商品；在已有子分類的父節點掛商品回傳 `409 CATEGORY_NOT_LEAF`；在已有商品的葉節點新增子分類回傳 `409 CATEGORY_HAS_PRODUCTS`。<br/>4. 刪除底下仍有子分類的節點回傳 `409 CATEGORY_HAS_CHILDREN`；刪除仍有商品（含封存）的節點回傳 `409 CATEGORY_HAS_PRODUCTS`。 |
| `CAT-FR-005` | 1. SPU 圖片超過 10 張或非空清單未指定剛好 1 張主圖回傳 `400 INVALID_REQUEST`；上架缺主圖或移除上架中商品的主圖回傳 `409 PRIMARY_IMAGE_REQUIRED`；SKU 可選配 1 張規格圖。<br/>2. 提交 `http://`、`javascript:`、`data:`、任何 IP 網址（含 `https://127.0.0.1/...`、`https://127.0.0.0x1/...`、`https://2130706433/...`、`https://169.254.169.254/...`、IPv6）、含帳號密碼、含 443 以外埠、`https://localhost/...`、`https://foo.localhost/...`、結尾句點或含 `\u0000` 之 URL 一律回傳 `400 INVALID_REQUEST`，且後端無任何對外 HTTP 抓取請求。<br/>3. 合法 `https://` 圖片 URL 可正常儲存與回傳。 |
| `CAT-FR-006` | 1. 前台搜尋僅回傳 `ACTIVE` SPU；`DRAFT`、`INACTIVE`、`ARCHIVED` 皆不出現在搜尋結果，直打 PDP 回傳 `404`。<br/>2. 架上但全數 `ACTIVE` SKU 庫存為 0 的商品仍可於前台搜尋到並標示「暫時缺貨」。<br/>3. P0a 關鍵字可比對 SPU 標題、品牌、分類名稱（含上層）與可售 SKU 的規格值。<br/>4. 多 SKU 商品於搜尋結果正確回傳 `ACTIVE` SKU 的最低價（`minPriceMinor`）與最高價（`maxPriceMinor`，單位：分）區間（排除 `INACTIVE` SKU）。 |
| `CAT-FR-007` | 1. 選取父分類可篩選出底下所有子分類之商品；價格區間符合任一 `ACTIVE` SKU 價即回傳；`minPriceMinor > maxPriceMinor` 或負數回傳 `400`；可依品牌篩選（P0 僅支援點擊品牌名稱看同品牌商品，無品牌清單 API）。<br/>2. 無關鍵字預設依最新上架排序、有關鍵字預設依相關性排序；`PRICE_ASC` 與 `PRICE_DESC` 皆依最低可售 SKU 價排序。<br/>3. 游標分頁預設 `size=20`、上限 `100`；`size <= 0`、`size > 100` 或竄改／跨條件重用 `cursor` 一律回傳 `400 INVALID_REQUEST`。 |
| `CAT-FR-008` | 1. 商品上架、下架、改價、封存後，透過 Outbox 非同步更新 `mercato_search` 讀模型，正常於數秒內於搜尋結果生效；重複或亂序事件不覆蓋較新版本。<br/>2. 下架或改價提交後，立即呼叫 PDP 與結帳 API 皆即時反映最新狀態與價格（回源讀 `catalog`）。 |
| `CAT-FR-009` | 1. 兩個併發請求以相同商品 `expectedVersion` 更新同一 SPU 或其下 SKU（SKU 無獨立版本號），僅先提交者成功並遞增商品版本號，另一方回傳 `409 VERSION_CONFLICT` 且不覆蓋前者變更。 |
| `CAT-FR-010` | 1. 商品上下架、封存、改價與分類變更皆寫入審計紀錄（含 `actor`、時間、前後狀態、`correlationId`）。<br/>2. 執行下架或封存時，未提供 `reason` 或 trim 後長度為 4 字元或 501 字元皆回傳 `400 INVALID_REQUEST`（嚴禁靜默截斷）；5 字元與 500 字元可正常通過並完整記錄。 |

> **補充 NFR 驗收點**：ArchUnit／Spring Modulith 確認無跨 Schema 存取；搜尋輸入 `%`、`_`、`\`、`'`、emoji 不回 `500`，輸入 `\u0000` 或 `%zz` 回 `400`；全部錯誤符合 RFC 9457 `application/problem+json`；Outbox 投遞轉 `FAILED`、同步積壓與異常大量改價／下架指標可接入 Grafana 告警規則；P0a 切換 P0b OpenSearch 不破壞對外搜尋 API 契約。

### 7.2 跨團隊交棒清單（遵循省額度錯開派工順序）

為避免多角色同時在架構未定稿前重工，本模組採**兩階段錯開交棒**：

| 執行順序 | 承接人／角色 | 交付目標 | 對應重點 |
| :---: | :--- | :--- | :--- |
| **Step 1（先行）** | **Henry**（SA / SD） | 模組二 SA／SD、ERD、Sequence Diagrams 與既有文件差異收斂 | 1. 依據本 PRD 與第六節 5 項差異清單，拍板 `seller_id` 層級、SPU 狀態命名、最後一個 `ACTIVE` SKU 併發鎖定、價格儲存單位（元 vs 分）及 `brand`／SKU 規格屬性與圖片資料模型。<br/>2. 更新並對齊 `docs/mercato.md` 與 `docs/design/catalog-search.md`，產出完整 ERD、Outbox 同步與併發改價 Sequence Diagrams，以及專屬 `409` 業務錯誤碼清單。 |
| **Step 2（待 SA／SD 定稿後錯開交棒）** | **Mary**（QA） | Test Plan 與 RTM（需求追蹤矩陣） | 以 `CAT-FR-001` ～ `CAT-FR-010` 與 `CAT-NFR-001` ～ `CAT-NFR-005` 建立 RTM，設計狀態機負向測試、最後一個 `ACTIVE` SKU 防呆、樂觀鎖併發衝突、圖片 URL SSRF／XSS 靜態邊界、搜尋特殊字元／游標竄改與 `reason` 長度邊界案例。 |
| **Step 2（待 SA／SD 定稿後錯開交棒）** | **Dennis**（DevOps / SRE） | 告警基線與 P0b OpenSearch 維運規劃 | 建立 `catalog → search` 索引同步失敗（`FAILED`）、同步積壓延遲、異常大量改價／下架告警規則與 Grafana 儀表板；規劃 P0b OpenSearch 本機環境與壓測基準。 |
| **Step 2（待 SA／SD 定稿後錯開交棒）** | **Alex**（UI / UX） | 前後台商品目錄與搜尋 UI Spec | 依據定稿 SA/SD 設計前台分類導覽、搜尋篩選／排序、缺貨標示、多 SKU 價格區間、圖片 `referrerpolicy` 與破圖 fallback，以及後台 SPU/SKU 編輯、樂觀鎖衝突提示與下架／封存 `reason` 表單規格（自製 SPA 實作排程於 P1）。 |
| **Step 2（待 SA／SD 定稿後錯開交棒）** | **Joe / Hank**（Backend） | OpenAPI Spec、Flyway DB Schema 與程式碼實作 | 依據定稿 SA/SD 產出前後台 OpenAPI 契約、`mercato_catalog`／`mercato_search` Flyway migrations、權限點授權、樂觀鎖、Outbox 事件與審計留痕實作，並通過既有與新增整合測試。 |
