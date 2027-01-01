# 模組四：購物車（Cart）PRD & SRS

> **文件用途**：作為 `mercato` 模組四「購物車（`cart`）」的產品需求（PRD）與軟體需求規格（SRS）單一事實來源（SSOT），供架構設計（SA/SD）、OpenAPI 契約、介面規格（UI）、後端實作（API/DB）、測試追蹤矩陣（RTM）與維運監控基線直接參照。
> **依據文件**：[`mercato.md`](../mercato.md) v1.5.1、[`ADR-0001`](../adr/ADR-0001-naming-schema-per-module-and-boundary-enforcement.md)、[`ADR-0012`](../adr/ADR-0012-jooq-data-access.md)、[`docs/iam/prd-srs.md`](../iam/prd-srs.md)、[`docs/catalog/prd-srs.md`](../catalog/prd-srs.md)、[`docs/inventory/prd-srs.md`](../inventory/prd-srs.md)
> **所屬模組**：`cart`（PostgreSQL Schema：`mercato_cart`）
> **版本與狀態**：v1.0（2027-01-01）— 依據 Owner 2027-01-01 逐條拍板之模組四 5 項核心需求定稿，待架構師 Henry 於 SA/SD 階段完成既有資產與擱置 PR #23 評估收斂
> **關聯設計文件**：[`docs/design/cart.md`](../design/cart.md)
> **需求編號空間**：功能需求 `CART-FR-001` ～ `CART-FR-008`、非功能需求 `CART-NFR-001` ～ `CART-NFR-005`

---

## 一、文件資訊、產品背景、需求編號與階段範圍

### 1.1 產品背景與模組定位

購物車（`cart`）是 `mercato` 電商平台 P0a 交易核心（第 6 項）中承接「商品瀏覽（`catalog`）」與「結帳下單（`ordering`）」的關鍵橋樑。買家於商品詳情頁選購多個規格（SKU）後，透過購物車暫存意願清單、跨裝置同步選購進度、於結帳前即時檢視最新價格與可售庫存狀態，並可勾選全部或部分品項進入結帳流程。

本模組的系統邊界設計遵循以下核心原則：
- **不預留庫存、不鎖定價格**：對齊 [`docs/inventory/prd-srs.md`](../inventory/prd-srs.md)（`INV-FR-003`），購物車僅記錄買家的選購意願與加入當下的價格基準，絕不預留或鎖定庫存，亦不鎖定成交價；實際庫存預留與價格確認留待結帳建立訂單時由 `ordering` 與 `inventory` 執行。
- **不自動刪改、即時提示多警示**：商品價格波動、庫存不足或下架時，系統絕不擅自刪除品項或更動數量，改為於查詢時即時比對並回報可並存的警示旗標，將決策權完整留給買家。
- **跨模組無強耦合**：`cart` 獨佔 `mercato_cart` Schema，僅透過 `catalog.api`、`inventory.api` 公開介面即時讀取商品與庫存，並訂閱訂單事件執行下單後的精準扣減，嚴禁跨 Schema 外鍵與 `JOIN`。

### 1.2 專案階段範圍與明確不做（Non-Goals）

| 階段 | 定位 | 本模組（`cart`）涵蓋範圍 |
| :--- | :--- | :--- |
| **P0（本階段實作）** | 已登入買家單車交易核心 | 僅支援已登入買家（`ROLE_BUYER`），每帳號一台持久化購物車；查詢購物車即時向 `catalog` 取得最新價格／狀態、向 `inventory` 取得最新 `availableQty`（絕不預留庫存）；不自動刪改品項，回報可並存警示（`PRICE_CHANGED`、`OUT_OF_STOCK`、`INSUFFICIENT_STOCK`、`ITEM_UNAVAILABLE`）；加入（`POST`）合併累加並更新基準價、改數量（`PUT`）設定精確數量並保留原基準價；移除單一品項與清空整車皆具冪等性；每車最多 50 種 SKU、單 SKU 最多 99 件（可設定，支援降限相容）；下單後按實際購買數量精準扣減（支援部分勾選結帳）；同帳號多裝置併發一致與嚴格資料隔離 |
| **P1（前台體驗擴充）** | 訪客購物車與登入合併 | 未登入訪客購物車（Cookie／Session 暫存）及登入後與帳號購物車合併（合併時遵守 50 SKU／99 件上限與基準價刷新規則）；買家前台（Nuxt）購物車 CSR 介面 |
| **P2（多賣家與促銷平台化）** | 多賣家分組與促銷預覽 | 購物車依 `seller_id` 分組顯示與跨賣家拆單預覽；優惠券、滿額折抵與運費試算整合 |

#### P0 明確不做（Non-Goals）

以下項目明確排除於 P0 範圍之外，避免需求蔓延與過度設計：
1. **訪客購物車與登入合併**：P0 不提供匿名／未登入購物車，亦不實作訪客車合併至會員車邏輯（留待 P1）。
2. **跨賣家拆單顯示與多賣家分組**：P0 為單一自營賣家上線，購物車不實作依賣家分組之購物車群組與拆單小計（留待 P2）。
3. **優惠券、折扣與運費試算**：購物車不計算優惠券折抵、促銷滿減、會員折扣或運費估算，僅呈現單價與品項小計。
4. **庫存預留與價格鎖定**：加入購物車與查詢購物車絕不向 `inventory` 發起預留，亦不保證結帳當下價格不變。
5. **願望清單（Wishlist）／稍後再買（Save for Later）**：不提供收藏清單、移至稍後購買或跨車轉移功能。

### 1.3 需求編號索引（供 QA RTM 與 SA/SD 參照）

#### 功能需求（Functional Requirements）

| 需求編號 | 名稱 | P0 範圍 | P1 / P2 預留 |
| :--- | :--- | :--- | :--- |
| `CART-FR-001` | 查詢購物車與即時狀態比對、多警示並存 | `GET /api/v1/cart` 即時向 `catalog` 取最新價格／狀態、向 `inventory` 取最新 `availableQty`；絕不預留庫存；不自動刪改品項，支援同時回報 `PRICE_CHANGED`、`OUT_OF_STOCK`、`INSUFFICIENT_STOCK`、`ITEM_UNAVAILABLE` 多警示並存 | P2：回傳 `seller_id` 分組資訊 |
| `CART-FR-002` | 加入購物車與合併累加（更新基準價） | `POST /api/v1/cart/items`：草稿／已下架／不存在 SKU 直接拒絕（`409 ITEM_UNAVAILABLE`）；上架但缺貨（庫存 0）允許加入並立即帶出 `OUT_OF_STOCK` 警示；已存在 SKU 合併累加數量並將基準價（`added_price`／`added_price_version`）更新為當下最新價 | P1：訪客車登入合併重用累加與刷新規則 |
| `CART-FR-003` | 修改品項數量（保留原基準價） | `PUT /api/v1/cart/items/{skuId}`：設定精確數量，保留原 `added_price`／`added_price_version` 不變，維持漲／降價警示直到買家確認或重加；SKU 不在車內回 `404`；傳入 `0`、負數或非整數回 `400` | — |
| `CART-FR-004` | 移除單一品項與清空整車（冪等刪除） | `DELETE /api/v1/cart/items/{skuId}` 移除單一 SKU、`DELETE /api/v1/cart` 清空整車；移除與清空一律走明確刪除動作（不得用 `PUT quantity=0` 替代），兩者皆具冪等性 | — |
| `CART-FR-005` | 容量上限與降限相容規則 | 預設每車最多 50 個不同 SKU、單一 SKU 最多 99 件（系統可設定）；單次輸入 `<= 0`、非整數或超過單品上限回 `400`；累加或新增致超過上限回 `409 CART_LIMIT_EXCEEDED`；系統調低上限後，車內已超標品項允許減少數量或刪除，僅禁止新增或調高 | — |
| `CART-FR-006` | 下單後精準扣減（支援部分勾選結帳） | 訂單成立後由 `cart` 訂閱訂單事件，按實際購買數量精準扣減；扣至 `<= 0` 移除該列；保留多裝置併發新加的 SKU 與未勾選／超額數量；扣減失敗不影響訂單與庫存 | P2：跨賣家拆單結帳按 `checkoutId` 整批扣減 |
| `CART-FR-007` | 同帳號多裝置併發一致性 | 同帳號多裝置同時加入、改數量、移除、清空、扣減具備序列化一致性，避免重複建車、遺失更新（Lost Update）或突破 50 SKU／99 件上限 | — |
| `CART-FR-008` | 買家範圍、資料隔離與錯誤契約 | P0 僅限已登入買家（`ROLE_BUYER`），每帳號一台持久化車；後台角色不得使用買家購物車端點；嚴格依 Token 主體隔離，跨帳號越權一律拒絕；全面採用 RFC 9457 `application/problem+json` | P1：未登入訪客匿名購物車隔離 |

#### 非功能需求（Non-Functional Requirements）

| 需求編號 | 類別 | 核心目標 |
| :--- | :--- | :--- |
| `CART-NFR-001` | 併發安全 | 同買家所有寫入操作透過買家購物車列鎖定確保線性化，零重複建車、零遺失更新、零超限寫入，且維持短交易不於鎖內執行耗時外部呼叫 |
| `CART-NFR-002` | 效能與批次查詢（避免 N+1） | 查詢購物車時向 `catalog` 與 `inventory` 採單次批次介面讀取（避免 50 個 SKU 產生 50 次 N+1 查詢）；依賴模組不可用時回 `503`，不得誤判為缺貨或下架 |
| `CART-NFR-003` | 資料一致性與模組邊界 | 獨佔 `mercato_cart` Schema，禁跨 Schema FK／`JOIN`；金額採最小貨幣單位整數並防溢位；時間由應用層 `Clock` 注入（禁 SQL `NOW()`）；由 `arch-tests/` 於 CI 強制把關 |
| `CART-NFR-004` | 可觀測性與稽核 | 對接 OpenTelemetry 與 Grafana LGTM，串聯 `correlationId`、`traceparent`；指標標籤遵守低基數規範（不帶 `buyerId`／`skuId`）；異常與依賴故障可追蹤告警 |
| `CART-NFR-005` | 擴充性預留 | 預留 P1 訪客購物車與登入合併模型、P2 多賣家（`seller_id`）分組與多幣別（`currency`）擴充空間，不影響既有 API 相容性 |

### 1.4 設計定案（SA／SD 補註）

需求範圍與數值不變。以下是本文交給 SA／SD 決定，或容易誤解的地方，細節見 [`docs/design/cart.md`](../design/cart.md) 與 [`ADR-0015`](../adr/ADR-0015-cart-without-holds-event-deduction-and-non-idempotent-add.md)。

- **不回傳庫存數量**：本文的 `availableQty` 只供 `cart` 內部計算警示。回應只有 `OUT_OF_STOCK`、`INSUFFICIENT_STOCK`，沒有數量，與公開的可售查詢一致。
- **移除與清空回 `204`**，沒有內容，也不查 `catalog` 與 `inventory`。
- **扣減只走訂單事件**，沒有同步介面。事件的買家識別就是 Token 的 `sub`。
- **`503` 或 `409` 代表沒有寫入**：商品與庫存在取得購物車鎖之前查完，提交後不再查詢。
- **上限各管各的**：種類超標時，車內既有 SKU 仍可在件數上限內增加；`PUT` 調高時，原數量未超標回 `400`，已超標回 `409`。
- **小計與總金額**：查不到的 SKU 只回 `ITEM_UNAVAILABLE`；總金額不計入 `ITEM_UNAVAILABLE` 與 `OUT_OF_STOCK` 的品項。
- **PR #23**：從最新 `main` 重新開分支，取用它的 migration、檢查邏輯與測試。逐檔盤點見[設計第十二節](../design/cart.md#十二pr-23-盤點)。

---

## 二、角色與權限矩陣（接軌模組一 IAM）

本模組完全對接 [`docs/iam/prd-srs.md`](../iam/prd-srs.md) 的雙 Realm 隔離與帳號狀態即時檢查規範（`mercato-buyer` 與 `mercato-staff` 嚴格分離）：

| 角色 | 所屬 Realm / 授權範圍 | 階段狀態 | 本模組操作權限與邊界 |
| :--- | :--- | :--- | :--- |
| **已登入買家（`ROLE_BUYER`）** | `mercato-buyer`（`ACTIVE` 狀態） | **P0 啟用** | 可存取 `/api/v1/cart/**` 全套端點（查詢、加入、改數量、移除、清空），且**僅限操作 Token 綁定之自身 `buyer_id` 購物車**；帳號非 `ACTIVE`（停權／停用／註銷）一律回 `403 ACCOUNT_NOT_ACTIVE` |
| **未登入訪客（`GUEST`）** | 無 Token／匿名 | **P0 拒絕**（P1 啟用訪客車） | 存取任何 `/api/v1/cart/**` 端點一律回傳 `401 UNAUTHENTICATED`；P0 不建立匿名暫存購物車 |
| **平台員工（`OPS_ADMIN`／`SUPER_ADMIN`）** | `mercato-staff`（`scope_type = PLATFORM`） | **P0 禁止使用前台車** | **嚴禁誤用買家購物車端點**：持 `mercato-staff` Token 呼叫 `/api/v1/cart/**` 一律回傳 `403 FORBIDDEN`；後台管理帳號不具備買家購物車 |
| **系統服務／內部模組（`ordering`）** | 訂單事件 | **P0 啟用** | 訂單成立後由 `ordering` 發出事件，`cart` 訂閱 `mercato.order.events.v1` 執行精準扣減；不提供同步介面，也不對外暴露扣減 HTTP 端點 |
| **賣家角色（`SELLER_OWNER`／`SELLER_STAFF`）** | `mercato-buyer`（`scope_type = SELLER`） | **P2 預留** | 若以買家身分登入 `mercato-buyer` 且具 `ROLE_BUYER`，僅可操作自身買家購物車；不可存取任何其他買家之購物車 |

> **跨帳號隔離原則**：購物車 REST API 路徑不接受外部傳入 `buyerId` 參數，所有操作一律從已驗證 JWT 的 `subject`（`buyer_id`）解析目標購物車，從路由設計上杜絕 IDOR 跨帳號存取；若透過內部介面或測試路徑嘗試操作非本人品項（例如 `PUT /api/v1/cart/items/{skuId}` 指定不在本人購物車內的 `skuId`），一律回傳 `404 NOT_FOUND`，不透露該 SKU 是否存在於他人購物車。

---

## 三、功能需求（FR）與業務規則（Owner 2027-01-01 拍板定案）

### `CART-FR-001`：查詢購物車與即時狀態比對、多警示並存（P0 實作）

- **需求描述**：買家查詢購物車時，系統須即時彙整最新商品目錄與可售庫存狀態，在不自動刪改買家品項與不預留庫存的前提下，完整呈現所有並存的異常警示，協助買家於結帳前做出判斷。
- **業務規則**：
  1. **空車回應**：已登入買家首次查詢尚未建車、或已清空購物車時，正常回傳 `200 OK` 與空品項清單（`items: []`、總件數 `0`、總金額 `0`），不應回傳 `404`。
  2. **即時回源比對（不預留庫存）**：
     - 每次 `GET /api/v1/cart` 必須即時向 `catalog` 取得車內所有 SKU 的最新商品／規格狀態、名稱、規格屬性、最新單價（`currentPriceMinor`、`currentPriceVersion`）與幣別。
     - 同時即時向 `inventory` 取得車內所有 SKU 的最新可售庫存（`availableQty`）。
     - 查詢過程**絕不預留或鎖定庫存**，亦不回寫更新購物車內的基準價（`added_price`／`added_price_version`）。
  3. **不自動刪改原則**：即便商品已下架、SKU 已停售、價格上漲／下跌、庫存歸零或少於購物車數量，系統**絕不自動刪除品項，亦不自動調降數量**。
  4. **四種警示與多警示並存規則**：每個購物車品項獨立回報警示集合（`warnings`），以下四種警示**可依實際條件同時並存**：
     - `ITEM_UNAVAILABLE`：SKU 不存在、SKU 停售（`INACTIVE`）或所屬商品非上架狀態（`DRAFT`／`INACTIVE`／`ARCHIVED`）。
     - `PRICE_CHANGED`：最新單價與該品項儲存的基準價不一致（比較金額與幣別，不比較版本；改價後又改回原價時不警示）；前端可據此對比 `addedPriceMinor` 與 `currentPriceMinor` 顯示漲價或降價提示。
     - `OUT_OF_STOCK`：該 SKU 最新可售庫存 `availableQty == 0`。
     - `INSUFFICIENT_STOCK`：該 SKU 最新可售庫存 `0 < availableQty < quantity`（有貨但不足以滿足車內欲購數量）。
     - *並存範例*：若一項原本加入時為 1,000 元、買家欲購 3 件的 SKU，目前漲價為 1,200 元且庫存僅剩 1 件，該品項須同時回報 `["PRICE_CHANGED", "INSUFFICIENT_STOCK"]`；若該 SKU 同時已下架且價格亦變動且庫存為 0，則依實際查得資料回報並存警示（具體當 `ITEM_UNAVAILABLE` 與價格／庫存警示並存時之細部呈現與小計是否計入不可售品項，由 SA/SD 明確定案並對齊 OpenAPI）。

### `CART-FR-002`：加入購物車與合併累加（更新基準價）（P0 實作）

- **需求描述**：買家將指定 SKU 與數量加入購物車；若車內已有相同 SKU 則合併累加數量，並同步將該品項的基準價刷新為當下最新價。
- **業務規則**：
  1. **輸入驗證**：
     - `skuId` 必填且須符合合法識別碼格式（空白或格式不合法回 `400 INVALID_REQUEST`）。
     - `quantity` 須為嚴格 JSON 整數且介於 `1` 至單一 SKU 數量上限（預設 `99`）；傳入 `0`、負數、小數、字串或超過上限一律回 `400 INVALID_REQUEST`，且不改變購物車。
  2. **即時檢查商品可售性**：
     - 加入前即時向 `catalog` 查詢該 SKU。
     - 若 SKU 不存在、已停售（`INACTIVE`）或所屬商品為草稿（`DRAFT`）／已下架（`INACTIVE`）／已封存（`ARCHIVED`），**直接拒絕並回傳 `409 ITEM_UNAVAILABLE`**，不寫入購物車。
  3. **缺貨可先加入並立即警示**：
     - 若商品與 SKU 處於上架可售狀態，但即時查詢 `inventory` 顯示 `availableQty == 0`（暫時缺貨）或 `availableQty < 累加後數量`，**允許加入購物車**，並於回應的購物車檢視中**立即帶出 `OUT_OF_STOCK`（或 `INSUFFICIENT_STOCK`）警示**；實際缺貨阻擋留待結帳階段執行。
  4. **合併累加與基準價更新規則**：
     - 若該 SKU 尚未在車內：新增品項列，記錄 `quantity` 與當下最新價格基準（`added_price_minor`、`added_currency`、`added_price_version`）。
     - 若該 SKU 已在車內：**將數量累加（`existingQty + quantity`）**，且**將該品項的基準價（`added_price_minor`、`added_price_version`）更新為當下最新價**（代表買家再次看到最新價並主動加入，解除舊價差警示）。
     - 每次 `POST /api/v1/cart/items` 重送皆視為一次新的加入動作並逐次累加（不採冪等去重，對齊 `mercato.md` 第 6 項）。

### `CART-FR-003`：修改品項數量（保留原基準價）（P0 實作）

- **需求描述**：允許買家於購物車頁直接將車內既有品項設定為精確數量，同時保留原本加入時的基準價不變，避免靜默消除價格變動提醒。
- **業務規則**：
  1. **目標存在性檢查**：呼叫 `PUT /api/v1/cart/items/{skuId}` 時，若該買家尚無購物車或該 `skuId` 不在本人購物車內，一律回傳 **`404 NOT_FOUND`**（不得由 `PUT` 隱式新增品項）。
  2. **嚴格數量驗證**：
     - `quantity` 須為嚴格 JSON 整數且 `>= 1`；傳入 **`0`、負數、非整數（如浮點數或字串）** 一律回傳 **`400 INVALID_REQUEST`**，絕不將 `quantity = 0` 視為隱式刪除。
     - 若 `quantity` 超過系統設定之單一 SKU 上限（預設 `99`），依 `CART-FR-005` 拒絕。
  3. **設定精確數量與保留基準價**：
     - 將該 SKU 的數量更新為請求指定之精確數值（最後寫入者勝出，Last-Write-Wins）。
     - **保留原有的 `added_price_minor` 與 `added_price_version` 不變**，使原先已存在的 `PRICE_CHANGED`（漲價或降價）警示得以維持，直到買家確認結帳或再次執行「加入購物車（`POST`）」為止。
  4. **回應即時狀態**：更新成功後回傳最新完整購物車狀態（含即時價格、庫存與所有並存警示）。

### `CART-FR-004`：移除單一品項與清空整車（冪等刪除）（P0 實作）

- **需求描述**：提供明確且具冪等性的刪除操作，讓買家可移除單一不欲購買的品項或一鍵清空整台購物車。
- **業務規則**：
  1. **移除單一品項（`DELETE /api/v1/cart/items/{skuId}`）**：
     - 驗證 `skuId` 格式合法（格式不合法回 `400 INVALID_REQUEST`）。
     - 若該 SKU 存在於本人購物車內，刪除該列並更新購物車 `updated_at`。
     - **冪等性**：若該買家尚無購物車，或該 `skuId` 本就不在本人購物車內，仍視為成功，回傳 `204 No Content`，不回傳 `404` 或錯誤。
  2. **清空整車（`DELETE /api/v1/cart`）**：
     - 移除該買家購物車內所有品項列。
     - **冪等性**：若該買家尚無購物車或車內原已為空，仍正常回傳 `204 No Content`，不報錯。
  3. **明確刪除語意**：移除單一品項與清空整車一律走 `DELETE` 端點，不支援以 `PUT quantity = 0` 代替刪除。

### `CART-FR-005`：容量上限與降限相容規則（P0 實作）

- **需求描述**：限制單台購物車的 SKU 種類數與單品件數，避免異常龐大購物車拖垮查詢與結帳效能，同時確保未來營運調低上限時不會卡死既有用戶的縮減與清理操作。
- **業務規則**：
  1. **系統可設定參數**：
     - 每台購物車最多不同 SKU 種類數（`max-distinct-skus`）：預設 **`50`**，為系統可設定參數。
     - 單一 SKU 最多件數（`max-qty-per-sku`）：預設 **`99`**，為系統可設定參數。
  2. **上限驗證與錯誤碼區分**：
     - **單次輸入不合法**：請求的 `quantity <= 0`、非整數或單次輸入即超過 `max-qty-per-sku`（例如單次傳入 `100`），回傳 **`400 INVALID_REQUEST`**。
     - **累加或新增超限**：單次輸入合法（如 `1`～`99`），但加入後導致該 SKU 總數量超過 `max-qty-per-sku`，或加入新 SKU 導致車內不同 SKU 總數超過 `max-distinct-skus`，回傳 **`409 CART_LIMIT_EXCEEDED`**（並附帶上限細節），且購物車內容維持不變。
  3. **調低上限後的相容保護（Grandfathering / 降限相容）**：
     - 若系統未來將 `max-distinct-skus` 或 `max-qty-per-sku` 調低（例如由 50 調為 30，或由 99 調為 20），買家車內既有已超標的品項與數量**完全保留、不自動刪改**。
     - 處於超標狀態時：
       - **允許減少數量**：對已超標 SKU 執行 `PUT` 將數量調小（即使調整後仍大於新上限，只要 `newQty < currentQty` 且 `newQty >= 1`）或對任何品項執行 `PUT` 調降數量，必須放行。
       - **允許移除與清空**：執行 `DELETE` 移除單一品項或清空整車，必須放行。
       - **禁止新增或調高**：當車內不同 SKU 數 `>= 新上限` 時，禁止新增不同 SKU（回 `409 CART_LIMIT_EXCEEDED`）；當單品累加或調高後超過新上限（或車內種類數已超標且試圖增加數量，依 SA/SD 明確定義邊界），回 `409 CART_LIMIT_EXCEEDED` 拒絕。

### `CART-FR-006`：下單後精準扣減（支援部分勾選結帳）（P0 實作）

- **需求描述**：買家結帳建立訂單成功後，僅從購物車中扣除本次實際下單的 SKU 與數量，精準保留未勾選品項與結帳期間買家於其他裝置新加入的品項或數量。
- **業務規則**：
  1. **觸發時機與介面**：訂單模組（`ordering`）建立訂單時寫出訂單建立事件，由 `cart` 消費 `mercato.order.events.v1` 觸發扣減。不提供同步呼叫的介面。
  2. **按實際購買數量精準扣減**：
     - 針對本次訂單的每一筆 `(skuId, purchasedQty)`：
       - 若車內該 SKU 當前數量 `currentQty > purchasedQty`：更新為 `currentQty - purchasedQty`（保留超額數量與原基準價）。
       - 若車內該 SKU 當前數量 `currentQty <= purchasedQty`：直接移除該品項列（扣至 `<= 0` 移除，絕不出現負數或 `0` 列）。
       - 若車內已無該 SKU（例如買家結帳期間手動移除）：安全略過（No-Op）。
     - **不影響未勾選與新加品項**：支援買家僅勾選購物車內部分品項結帳；未在本次訂單清單中的 SKU，以及買家於結帳途中從另一裝置新加入的不同 SKU，一律完整保留。
  3. **冪等與故障隔離**：
     - 同一筆訂單的扣減僅能生效一次（由事件消費端 Inbox 去重確保，避免重送導致重複扣減）。
     - 扣減行為只看數量、不區分是哪一次加入（對齊 `mercato.md` 第 7 項）。
     - **不影響主交易**：扣減以事件非同步執行，失敗不得回滾或影響已成立的訂單與庫存預留。
  4. **全程不鎖定庫存**：購物車扣減僅操作 `mercato_cart` 資料表，不觸碰 `mercato_inventory`。

### `CART-FR-007`：同帳號多裝置併發一致性（P0 實作）

- **需求描述**：確保同一買家同時在手機、網頁等多裝置操作購物車，或操作當下恰逢結帳訂單扣減時，資料狀態仍維持嚴格一致性。
- **業務規則**：
  1. **防重複建車**：同一買家於尚無購物車時，多裝置同時發起首次加入請求，資料庫須保證僅建立一台購物車（`buyer_id` 唯一約束＋衝突安全建車），零 `500` 唯一鍵衝突錯誤。
  2. **防遺失更新（Lost Update）**：同帳號多裝置同時對同一 SKU 執行 `POST` 累加（例如同時各加 1 件），最終數量必須等於兩次累加之總和，絕不互相覆蓋遺失更新。
  3. **防突破容量上限**：當車內已有 49 個不同 SKU，兩台裝置同時加入兩個不同的新 SKU（第 50 與第 51 種）時，必須恰好 1 筆成功、1 筆回傳 `409 CART_LIMIT_EXCEEDED`，絕不可讓車內出現 51 種 SKU；單品數量接近 99 件之併發累加亦同。
  4. **操作線性化**：`POST`、`PUT`、`DELETE`（單品／清空）與下單扣減對同一買家購物車之寫入須具原子序列化保證，避免交錯讀寫造成殘留列或錯誤狀態。

### `CART-FR-008`：買家範圍、資料隔離與錯誤契約（P0 實作）

- **需求描述**：嚴格落實 P0 登入買家限定範圍、跨帳號隔離與全站一致的錯誤回應格式。
- **業務規則**：
  1. **P0 登入買家限定**：所有 `/api/v1/cart/**` 端點皆要求有效之 `mercato-buyer` JWT 且具備 `ROLE_BUYER`；未登入回 `401 UNAUTHENTICATED`，非買家角色或 `mercato-staff` 員工 Token 回 `403 FORBIDDEN`，帳號非 `ACTIVE` 回 `403 ACCOUNT_NOT_ACTIVE`。
  2. **每帳號一台持久化車**：以 `buyer_id` 為唯一識別持久化於 `mercato_cart.carts`，跨裝置登入同一帳號一律看到同一台購物車。
  3. **標準錯誤格式**：所有錯誤回應一律採 RFC 9457 `application/problem+json`，附帶 `code`、`correlationId`（必要時附帶 `details`），錯誤碼完全對齊 [`mercato.md`](../mercato.md) 第六節：
     - 輸入格式錯誤（非法 `skuId`、`quantity <= 0`、非整數、單次超過上限）：`400 INVALID_REQUEST`
     - 未登入或 Token 無效：`401 UNAUTHENTICATED`
     - 角色不符或跨 Realm（如後台員工誤用）：`403 FORBIDDEN`
     - 買家帳號非 `ACTIVE`：`403 ACCOUNT_NOT_ACTIVE`
     - `PUT` 修改不在本人購物車內的 SKU：`404 NOT_FOUND`
     - 加入不可售商品（草稿／下架／停售／不存在）：`409 ITEM_UNAVAILABLE`
     - 累加件數或新增種類超過上限（含降限後禁止增加）：`409 CART_LIMIT_EXCEEDED`
     - 依賴模組（`catalog`、`inventory`、授權驗證）暫時不可用：`503 SERVICE_UNAVAILABLE`

---

## 四、非功能需求（NFR）

### `CART-NFR-001`：併發安全

1. **買家級別寫入序列化**：同一買家的所有購物車寫入交易（加入、改數量、移除、清空、扣減）須以行級鎖（如對 `mercato_cart.carts` 該 `buyer_id` 列執行 `INSERT ... ON CONFLICT DO NOTHING` 後 `SELECT ... FOR UPDATE`）序列化，徹底消除重複建車、遺失更新、第 50 種 SKU／第 99 件競態超限與扣減交錯問題。
2. **短交易約束**：取得購物車行鎖後，交易內應僅執行必要之資料庫讀寫，**避免在持有資料庫行鎖期間執行耗時外部網路呼叫**；對外回源查詢（`catalog`、`inventory`）應規劃合理逾時與交易邊界，防止單一慢查詢拖垮連線池。

### `CART-NFR-002`：效能與批次查詢（避免 N+1）

1. **批次外部查詢**：`GET /api/v1/cart`（及寫入後回傳購物車檢視時）必須將車內所有 `skuId`（最多 50 筆）彙整後，**以單次批次呼叫**分別向 `catalog.api` 取得商品／SKU 最新資訊與向 `inventory.api` 取得最新 `availableQty`，**嚴禁對每個品項逐筆查詢造成 N+1 問題**。
2. **依賴失敗明確降級**：若查詢購物車時 `catalog` 或 `inventory` 發生逾時或故障，整個請求須回傳 `503 SERVICE_UNAVAILABLE`，**絕不可靜默將查無結果的品項誤判為 `OUT_OF_STOCK` 或 `ITEM_UNAVAILABLE`**。
3. **回應延遲目標**：於 50 個品項滿載購物車下，單次查詢與寫入在正常負載下維持低延遲（p95 < 200 ms，不含網路傳輸，實際壓測基線於 P0b 校準）。

### `CART-NFR-003`：資料一致性與無跨 Schema FK

1. **Schema-per-Module 硬隔離**：`cart` 獨佔 `mercato_cart` Schema；嚴禁建立指向 `mercato_catalog`、`mercato_inventory`、`mercato_iam` 或 `mercato_ordering` 的外鍵，亦禁止任何跨 Schema `JOIN` 或視圖。
2. **金額與時間規範**：
   - 所有金額採整數最小貨幣單位（`*Minor`，台幣 1 元 = `100`）並搭配 `currency` 欄位；小計與總計計算須防範 `long` 整數溢位（不得因溢位拋出 `500`）。
   - 所有時間戳（`created_at`、`updated_at`）一律由應用層注入之 `Clock` 傳入（UTC `TIMESTAMPTZ`），**SQL 嚴禁使用 `NOW()` 或 `CURRENT_TIMESTAMP`**。
3. **資料完整性約束**：`mercato_cart.carts` 須具備 `UNIQUE (buyer_id)` 約束；`mercato_cart.cart_items` 須具備複合主鍵 `(cart_id, sku_id)`、`CHECK (quantity > 0)`、`CHECK (added_price_minor > 0)`、`CHECK (added_price_version >= 1)`。
4. **CI 自動守門**：所有跨模組依賴與套件封裝規則由 `arch-tests/`（ArchUnit＋Spring Modulith）於 CI 強制驗證。

### `CART-NFR-004`：可觀測性與稽核

1. **分散式追蹤與結構化日誌**：所有請求與內部扣減皆須透傳 `correlationId` 與 W3C `traceparent` 至 OpenTelemetry／Grafana LGTM（Prometheus／Mimir、Loki、Tempo）。
2. **低基數指標規範**：Prometheus 指標標籤不得放入高基數識別碼（如 `buyerId`、`cartId`、`skuId`），僅允許操作類型、警示類型、錯誤碼等有限維度。
3. **關鍵監控訊號**：監控購物車端點延遲與 5xx 比率、`catalog`／`inventory` 回源失敗（`503`）次數、`409 CART_LIMIT_EXCEEDED`／`ITEM_UNAVAILABLE` 異常尖峰、以及下單後扣減失敗次數（供告警排查）。

### `CART-NFR-005`：擴充性預留

1. **P1 訪客購物車與登入合併**：資料存取與業務服務層應將「購物車識別」與「品項合併規則（累加、上限檢核、基準價刷新）」解耦，使 P1 引入訪客暫存車（如匿名 `guest_token`）與登入合併時無須重寫核心驗證邏輯。
2. **P2 多賣家分組與拆單預覽**：`CartItemView` 預留由 `catalog` 回填 `sellerId`（與賣家顯示名稱）之擴充點，使 P2 可依 `sellerId` 分組呈現並支援多賣家拆單結帳。
3. **多幣別預留**：每筆購物車品項持久化 `added_currency`（P0 固定 `TWD`），保留未來跨幣別擴充彈性。

---

## 五、UML 圖表（Mermaid）

### 5.1 Use Case 圖：買家操作與跨模組互動

```mermaid
flowchart LR
    subgraph ACTORS["外部角色與上游模組"]
        BUYER(["已登入買家 ROLE_BUYER - P0 啟用"])
        GUEST(["未登入訪客 GUEST - P0 拒絕 / P1 訪客車"])
        STAFF(["後台員工 OPS_ADMIN / SUPER_ADMIN - P0 禁止誤用"])
        ORDERING(["模組 ordering - 下單後精準扣減"])
    end

    subgraph CART_SYS["模組四：購物車 cart - mercato_cart"]
        UC_GET(("查詢購物車與即時警示 GET /api/v1/cart"))
        UC_ADD(("加入購物車並更新基準價 POST /api/v1/cart/items"))
        UC_PUT(("修改數量並保留基準價 PUT /api/v1/cart/items/skuId"))
        UC_DEL_ONE(("移除單一品項 DELETE /api/v1/cart/items/skuId"))
        UC_CLEAR(("清空整車 DELETE /api/v1/cart"))
        UC_DEDUCT(("下單後精準扣減 訂閱訂單事件"))
    end

    subgraph DEPS["下游依賴模組 - 唯讀批次查詢"]
        CATALOG(["模組 catalog - 最新價格與上下架狀態"])
        INVENTORY(["模組 inventory - 最新 availableQty 不預留"])
    end

    BUYER --> UC_GET
    BUYER --> UC_ADD
    BUYER --> UC_PUT
    BUYER --> UC_DEL_ONE
    BUYER --> UC_CLEAR

    GUEST -. "401 UNAUTHENTICATED" .-> UC_GET
    STAFF -. "403 FORBIDDEN" .-> UC_GET

    ORDERING -. "訂單建立事件" .-> UC_DEDUCT

    UC_GET --> CATALOG
    UC_GET --> INVENTORY
    UC_ADD --> CATALOG
    UC_ADD --> INVENTORY
    UC_PUT --> CATALOG
    UC_PUT --> INVENTORY
```

### 5.2 購物車品項狀態與警示轉換／決策圖

```mermaid
flowchart TD
    START(["買家對購物車執行操作"]) --> OP{"操作類型"}

    OP -- "POST 加入購物車" --> CHK_CATALOG{"即時查詢 catalog：SKU 是否上架可售？"}
    CHK_CATALOG -- "否：草稿 / 下架 / 停售 / 不存在" --> REJ_UNAVAIL["拒絕：409 ITEM_UNAVAILABLE（不寫入購物車）"]
    CHK_CATALOG -- "是：上架可售（含暫時缺貨）" --> CHK_LIMIT_ADD{"檢查 50 SKU / 99 件上限與降限規則"}
    CHK_LIMIT_ADD -- "單次輸入 <= 0 或非整數或 > 上限" --> REJ_400["拒絕：400 INVALID_REQUEST"]
    CHK_LIMIT_ADD -- "累加或新增後超過上限" --> REJ_LIMIT["拒絕：409 CART_LIMIT_EXCEEDED"]
    CHK_LIMIT_ADD -- "通過" --> UPSERT_ADD["新增或合併累加數量，並更新基準價 added_price / added_price_version 為當下最新價"]
    UPSERT_ADD --> EVAL_WARN

    OP -- "PUT 修改數量" --> CHK_QTY{"輸入是否為 >= 1 之嚴格整數？"}
    CHK_QTY -- "否：0 / 負數 / 非整數" --> REJ_400
    CHK_QTY -- "是" --> CHK_EXIST{"SKU 是否存在於本人購物車？"}
    CHK_EXIST -- "否" --> REJ_404["拒絕：404 NOT_FOUND"]
    CHK_EXIST -- "是" --> CHK_LIMIT_PUT{"是否調降數量，或未超過單品上限？"}
    CHK_LIMIT_PUT -- "否：原數量已超標，仍試圖調高" --> REJ_LIMIT
    CHK_LIMIT_PUT -- "否：原數量未超標，調高後超過上限" --> REJ_400
    CHK_LIMIT_PUT -- "是（含降限後允許減少）" --> UPDATE_PUT["設定精確數量，保留原基準價 added_price 不變"]
    UPDATE_PUT --> EVAL_WARN

    OP -- "DELETE 移除或清空" --> DO_DEL["冪等刪除單一列或清空整車"]
    DO_DEL --> DONE_DEL(["回傳 204 No Content，不查 catalog 與 inventory"])

    OP -- "GET 查詢購物車" --> EVAL_WARN["批次查詢 catalog 最新價與狀態、inventory 最新 availableQty（絕不預留庫存、絕不自動刪改品項）"]

    EVAL_WARN --> W_UNAVAIL{"catalog 狀態非上架或不存在？"}
    W_UNAVAIL -- "是" --> TAG_UNAVAIL["加入警示 ITEM_UNAVAILABLE"]
    W_UNAVAIL -- "否" --> W_PRICE
    TAG_UNAVAIL --> W_PRICE

    W_PRICE{"currentPriceMinor != addedPriceMinor？"}
    W_PRICE -- "是" --> TAG_PRICE["加入警示 PRICE_CHANGED（可並存）"]
    W_PRICE -- "否" --> W_STOCK
    TAG_PRICE --> W_STOCK

    W_STOCK{"檢視 inventory availableQty"}
    W_STOCK -- "availableQty == 0" --> TAG_OOS["加入警示 OUT_OF_STOCK（可並存）"]
    W_STOCK -- "0 < availableQty < quantity" --> TAG_INSUFF["加入警示 INSUFFICIENT_STOCK（可並存）"]
    W_STOCK -- "availableQty >= quantity" --> DONE(["回傳最新購物車檢視"])
    TAG_OOS --> DONE
    TAG_INSUFF --> DONE
```

### 5.3 多裝置併發修改與下單精準扣減循序圖（Sequence Diagram）

```mermaid
sequenceDiagram
    autonumber
    participant DevA as 買家裝置 A
    participant DevB as 買家裝置 B
    participant Ord as 模組 ordering（結帳）
    participant Cart as 模組 cart（CartService）
    participant DB as PostgreSQL（mercato_cart）
    participant CatInv as catalog / inventory（批次唯讀）

    Note over DevA,DevB: 情境一：多裝置同時對同一 SKU 加入購物車（防止重複建車與遺失更新）
    par 裝置 A 加入 SKU-1（+2 件）
        DevA->>Cart: POST /api/v1/cart/items (SKU-1, qty=2)
        Cart->>CatInv: 取得行鎖前，批次讀取車內 SKU 與 SKU-1 的最新價格、狀態與庫存（失敗回 503，不寫入）
        Cart->>DB: BEGIN，INSERT carts ON CONFLICT DO NOTHING
        Cart->>DB: SELECT carts WHERE buyer_id = B1 FOR UPDATE（取得買家車行鎖）
        Cart->>DB: 檢查 50 SKU / 99 件上限，累加 SKU-1 數量 (+2) 並更新基準價
        Cart->>DB: 讀回全部品項，組出回應後 COMMIT（釋放行鎖）
        Cart-->>DevA: 200 OK（最新購物車與並存警示）
    and 裝置 B 同時加入 SKU-1（+3 件）
        DevB->>Cart: POST /api/v1/cart/items (SKU-1, qty=3)
        Cart->>CatInv: 取得行鎖前，批次讀取最新價格、狀態與庫存（失敗回 503，不寫入）
        Cart->>DB: BEGIN，INSERT carts ON CONFLICT DO NOTHING
        Cart->>DB: SELECT carts WHERE buyer_id = B1 FOR UPDATE（等待裝置 A 釋放行鎖）
        Note over Cart,DB: 裝置 A 提交後，裝置 B 取得行鎖並讀取到最新數量，避免 Lost Update
        Cart->>DB: 檢查上限，累加 SKU-1 數量 (+3) 並更新基準價（總計 +5）
        Cart->>DB: 讀回全部品項，組出回應後 COMMIT
        Cart-->>DevB: 200 OK（反映累計數量，無遺失更新）
    end

    Note over DevB,Ord: 情境二：部分品項結帳成功後精準扣減，同時裝置 B 新加 SKU-2
    par 結帳成立（僅購買 SKU-1 共 4 件）
        Ord-)Cart: 訂單建立事件（B1, [SKU-1: qty=4]）
        Cart->>DB: BEGIN，寫入 Inbox 去重紀錄，SELECT carts WHERE buyer_id = B1 FOR UPDATE
        Cart->>DB: SKU-1 數量 5 - 4 = 1（> 0 保留剩餘 1 件；若 <= 0 則 DELETE）
        Cart->>DB: COMMIT（不碰觸其他未勾選或新加 SKU）
    and 裝置 B 併發新加未結帳品項 SKU-2（+1 件）
        DevB->>Cart: POST /api/v1/cart/items (SKU-2, qty=1)
        Cart->>DB: SELECT carts WHERE buyer_id = B1 FOR UPDATE（與扣減序列化）
        Cart->>DB: 新增 SKU-2（qty=1），不遺失也不受扣減影響
        Cart->>DB: COMMIT
        Cart-->>DevB: 200 OK（保留 SKU-1 剩餘 1 件與新加 SKU-2 共 1 件）
    end
```

---

## 六、既有資產與擱置 PR #23（`feat/p0a-cart`）盤點與建議去留

在展開模組四詳細架構設計前，請架構師 Henry 於 SA/SD 階段統一盤點 `main` 上既有骨架與擱置中的 PR #23（[`#23 feat(cart): implement P0a Item 6 shopping cart`](https://github.com/joe830507/mercato-platform/pull/23)），決定沿用、局部重構或重開分支。

### 6.1 `main` 既有資產盤點

| 資產項目 | 檔案位置 | 現況摘要 |
| :--- | :--- | :--- |
| **模組骨架與 Schema 初始化** | `mercato-core/modules/cart/pom.xml`<br/>`mercato-core/modules/cart/src/main/resources/db/migration/cart/V1__init_schema.sql` | 僅包含空模組 Maven 設定與 `mercato_cart` Schema 初始化（`V1`），尚未建立任何資料表 |
| **公開與內部空介面** | `modules/cart/.../api/CartModuleApi.java`<br/>`modules/cart/.../internal/CartModuleInternal.java` | 僅為專案初期模組骨架佔位檔案，無實際業務邏輯 |
| **設計文件** | `docs/design/` | 目前尚無 `docs/design/cart.md` 與 `docs/api/cart-openapi.yaml`（前者已於 2027-01-02 補上） |

### 6.2 擱置 PR #23（`feat/p0a-cart`）完整盤點

PR #23（狀態：`OPEN`，基準分支：`main`，來源分支：`feat/p0a-cart`，共 2 筆 commits：`7933b6a`、`861472d`，異動 20 個檔案）已針對 P0a 第 6 項完成一版完整實作：

| 面向 | PR #23 既有實作內容 | 與本 PRD（v1.0）對齊度與盤點備註 |
| :--- | :--- | :--- |
| **資料表設計** | 新增 `V2__create_cart_tables.sql`（未動 `V1`）：<br/>- `mercato_cart.carts`（`cart_id` PK、`buyer_id` UNIQUE、`created_at`、`updated_at`）<br/>- `mercato_cart.cart_items`（`(cart_id, sku_id)` PK、`quantity > 0`、`added_price_minor > 0`、`added_currency`、`added_price_version >= 1`、`created_at`、`updated_at`）<br/>- 全數使用應用層注入 `Clock`，無跨 Schema FK／`JOIN` | **高度對齊** `CART-FR-001`～`008` 與 `CART-NFR-003`；需確認 Flyway 版本號與 `ADR-0012` jOOQ 程式碼產生配置 |
| **公開模組介面（`cart.api`）** | `CartModuleApi`（`@NamedInterface("api")`）：<br/>`getCart`、`addItem`、`updateItemQuantity`、`removeItem`、`clearCart`、`deductItems(buyerId, List<CartDeductionLine>)`；<br/>DTO／例外：`CartView`、`CartItemView`、`CartItemWarning`、`CartDeductionLine`、`CartLimitExceededException`、`CartItemUnavailableException` | **高度對齊**；`deductItems` 已採按量扣減至 0 移除並加入呼叫端交易，需由 SA/SD 確認後續 `ordering` 採事件消費（Inbox 去重）或同步呼叫時的冪等與交易隔離邊界 |
| **REST API 與驗證** | `CartController`（`/api/v1/cart/**`，限 `ROLE_BUYER`）：<br/>- `GET /api/v1/cart`<br/>- `POST /api/v1/cart/items`<br/>- `PUT /api/v1/cart/items/{skuId}`<br/>- `DELETE /api/v1/cart/items/{skuId}` 與 `DELETE /api/v1/cart`<br/>搭配 `StrictIntegerDeserializer`（僅接受 JSON 整數）、`CartExceptionHandler`（RFC 9457）、`CartProperties`（預設 50 SKU／99 件可設定） | **高度對齊**；第 2 筆 commit（`861472d`）已補強 `skuId` 格式檢查、非整數數量拒絕、小計／總計防 `Long.MAX_VALUE` 溢位、以及降限後禁止增加數量 |
| **併發鎖策略** | 每次寫入皆對買家購物車列執行 `INSERT ... ON CONFLICT DO NOTHING` ＋ `SELECT ... FOR UPDATE` 鎖定 `mercato_cart.carts`，序列化同買家所有寫入與扣減 | **符合 `CART-FR-007` 與 `CART-NFR-001`**；需由 SA/SD 檢視取得行鎖前後是否包含外部 `catalog`/`inventory` 呼叫，確保短交易不拉長鎖持有時間 |
| **測試覆蓋** | - `CartModuleIntegrationTest`（5 測試，489 行）：涵蓋重複建車、遺失更新、競態序列化、上限與降限相容、精準扣減與交易回滾<br/>- `CartIntegrationTest`（7 測試，658 行）：涵蓋權限矩陣、CRUD、買家隔離、上限、不可售／缺貨加入、價差與多警示並存、不預留庫存、HTTP 併發<br/>- `ModuleArchitectureTest`：10/10 通過 | 測試覆蓋面相當完整，可作為重構或沿用時的高價值回歸基線 |

### 6.3 給架構師 Henry（SA/SD）的評估與建議去留

PR #23 係於模組一（IAM 資料庫即時授權）、模組二（Catalog/Search 正式化）與模組三（Inventory 正式化＋`ADR-0012` jOOQ 導入）定稿之前開立，建議 Henry 於 SA/SD 階段依下列 5 項檢查點評估「**以 PR #23 為基礎 rebase 對齊重整**」或「**抽離設計重新實作**」：
1. **IAM 授權機制對齊**：確認 PR #23 的 `@PreAuthorize`／Security 設定是否已與現行 `main` 的 `mercato_iam` 資料庫即時授權（`ROLE_BUYER` 權限點、`403 ACCOUNT_NOT_ACTIVE` 帳號停權即時阻擋、跨 Realm 隔離）完全相容。
2. **資料存取規範對齊（`ADR-0012`）**：PR #23 的 `CartRepository` 係在導入 jOOQ 前撰寫（多為 `JdbcClient`），依 `ADR-0012` 評估新寫入／查詢應改用 jOOQ 或保留的邊界。
3. **跨模組 API 簽章對齊**：核對現行 `main` 上模組二 `catalog.api` 與模組三 `inventory.api` 的最新批次查詢介面，確認無 N+1 查詢，且依賴失敗時明確回傳 `503 SERVICE_UNAVAILABLE`。
4. **扣減冪等與事件消費設計**：確認 `deductItems` 未來對接模組五（`ordering`）時，如何透過 `mercato.order.events.v1`＋`InboxGuard` 確保同一訂單只扣一次，且扣減失敗不影響訂單與庫存。
5. **契約與設計文件補齊**：PR #23 缺少 `docs/design/cart.md` 與 OpenAPI 契約檔，須於 SA/SD 與 Step 2 補齊後再決定關閉或更新 PR #23。

---

## 七、驗收標準與交棒清單

### 7.1 功能驗收標準（對應 `CART-FR-001` ～ `CART-FR-008`）

| 需求編號 | 驗收標準（Acceptance Criteria） |
| :--- | :--- |
| `CART-FR-001` | 1. 查詢空車回傳 `200 OK` 與空清單。<br/>2. 每次 `GET /api/v1/cart` 即時反映 `catalog` 最新價格／狀態與 `inventory` 最新 `availableQty`，且不改變 `mercato_inventory` 任何預留量。<br/>3. 面對價格變動、缺貨、庫存不足、商品下架時，系統不自動刪除或修改數量，且能於單一品項上同時回報並存警示（如 `PRICE_CHANGED`＋`INSUFFICIENT_STOCK`）。 |
| `CART-FR-002` | 1. 加入草稿、已下架、停售或不存在的 SKU，回傳 `409 ITEM_UNAVAILABLE` 且購物車不變。<br/>2. 加入上架中但庫存為 `0` 的 SKU，成功寫入並立即於回應帶出 `OUT_OF_STOCK` 警示。<br/>3. 再次 `POST` 加入車內既有 SKU 時，數量正確累加，且基準價（`added_price`／`added_price_version`）更新為當下最新價，原 `PRICE_CHANGED` 警示消除。 |
| `CART-FR-003` | 1. `PUT /api/v1/cart/items/{skuId}` 將既有品項更新為精確數量，且**原基準價維持不變**，既有的 `PRICE_CHANGED` 警示仍持續顯示。<br/>2. 修改不在本人購物車內的 SKU 回傳 `404 NOT_FOUND`。<br/>3. 傳入 `quantity = 0`、負數、浮點數或字串回傳 `400 INVALID_REQUEST`。 |
| `CART-FR-004` | 1. `DELETE /api/v1/cart/items/{skuId}` 移除目標品項；移除不存在於車內之 SKU 仍冪等成功。<br/>2. `DELETE /api/v1/cart` 清空整車；對已空或尚未建車之買家呼叫仍冪等成功。<br/>3. 兩者都回 `204 No Content`，`catalog` 或 `inventory` 故障時仍可使用。 |
| `CART-FR-005` | 1. 單次輸入數量 `> 99`（或系統上限）回 `400 INVALID_REQUEST`；累加後超過 99 件或加入第 51 種不同 SKU 回 `409 CART_LIMIT_EXCEEDED`，購物車不變。<br/>2. 調低系統上限參數後，既有超標品項完整保留，允許執行 `PUT` 調降數量與 `DELETE` 移除／清空，僅禁止新增不同 SKU 或調高已超標 SKU 的數量（回 `409 CART_LIMIT_EXCEEDED`）。 |
| `CART-FR-006` | 1. 訂單建立事件送達後，按實際購買數量精準扣減：剩餘 `> 0` 保留餘額、扣至 `<= 0` 移除該列。<br/>2. 僅勾選部分品項結帳時，未勾選品項與結帳期間他裝置新加入之 SKU 皆完整保留；全程不鎖定庫存。 |
| `CART-FR-007` | 1. 同買家多執行緒／多裝置併發首次加入時僅建立一台購物車，無 `500` 錯誤。<br/>2. 同買家併發多次 `POST` 累加同一 SKU 無遺失更新；49 種 SKU 時併發加入 2 種新 SKU 恰好 1 成功、1 回 `409 CART_LIMIT_EXCEEDED`。 |
| `CART-FR-008` | 1. 未登入呼叫回 `401 UNAUTHENTICATED`；持 `mercato-staff`（`OPS_ADMIN`／`SUPER_ADMIN`）Token 呼叫回 `403 FORBIDDEN`；停權買家回 `403 ACCOUNT_NOT_ACTIVE`。<br/>2. 買家 A 無法讀取、修改或刪除買家 B 之購物車資料。<br/>3. 全部錯誤回應符合 RFC 9457 `application/problem+json`（含 `code`、`correlationId`）。 |

> **補充 NFR 驗收點**：`GET /api/v1/cart` 滿載 50 SKU 時對 `catalog` 與 `inventory` 各僅發起單次批次查詢（零 N+1）；依賴故障時回 `503 SERVICE_UNAVAILABLE` 而非誤報缺貨；`arch-tests/`（ArchUnit＋Spring Modulith）全數通過零跨 Schema 依賴；SQL 零 `NOW()`／`CURRENT_TIMESTAMP`；金額小計與總計不發生 `long` 溢位。

### 7.2 跨團隊錯開交棒順序

為避免在架構與契約定稿前多角色並行造成重工，本模組採**錯開交棒順序**：

| 執行順序 | 承接人／角色 | 交付目標 | 對應重點 |
| :---: | :--- | :--- | :--- |
| **Step 1（先行）** | **Henry**（SA / SD） | 模組四 SA／SD（`docs/design/cart.md`）與擱置 PR #23 評估決議 | 1. 依據本 PRD 與第六節盤點表，逐項評估 PR #23（`feat/p0a-cart`）的資料表、jOOQ 對齊、IAM 權限對齊、批次查詢與短交易鎖邊界，決定沿用重整或重開分支。<br/>2. 產出完整 ERD、Sequence Diagrams、多警示並存與小計計算細則、以及下單扣減對接 `ordering` 的事件／介面與冪等契約。 |
| **Step 2（待 SA／SD 定稿後）** | **後端團隊**（Backend） | OpenAPI Spec（`docs/api/cart-openapi.yaml`） | 依據定稿 SA／SD 產出 `/api/v1/cart/**` 完整 OpenAPI 契約（含請求／回應 Schema、四種警示枚舉、RFC 9457 錯誤碼與 `details` 結構）。 |
| **Step 3（待 OpenAPI 定稿後）** | **Alex**（UI / UX） | 買家購物車 UI Spec（供 P1 前台對接） | 依據定稿 OpenAPI 設計購物車列表、多警示並存樣式（漲／降價、缺貨、庫存不足、已下架）、數量加減與移除確認互動、容量上限提示與部分勾選結帳狀態。 |
| **Step 3（待 OpenAPI 定稿後）** | **Mary**（QA） | QA 測試計畫與 RTM（需求追蹤矩陣） | 以 `CART-FR-001` ～ `CART-FR-008` 與 `CART-NFR-001` ～ `CART-NFR-005` 建立 RTM，覆蓋多警示並存、`POST` 刷新基準價 vs `PUT` 保留基準價、50／99 上限與降限相容、下單精準扣減、多裝置併發與跨帳號／跨 Realm 隔離測試。 |
| **Step 4（待契約與測試計畫就緒後）** | **後端團隊**（Backend）與 **Dennis**（DevOps） | 模組四實作（收斂 PR #23 或新實作）與監控儀表板對接 | 完成 `mercato-core/modules/cart` 程式碼、Flyway migration、整合與併發測試、ArchUnit 驗證及 LGTM 監控指標對接。 |
