# 購物車（Cart）驗收測試計畫

> **目前狀態：規劃中／尚未實測。**
> 本計畫基準為遠端 `main` 的 `ea37ae3`（含 PRD v1.0、設計文件 `docs/design/cart.md`、ADR-0015 與 PR #23 盤點；後端 OpenAPI `docs/api/cart-openapi.yaml` 與程式碼 CT1～CT5 尚未交付）。需求對應與待驗範圍見[需求追蹤矩陣](qa-rtm.md)。擱置中之 PR #23 測試與設計中的 PostgreSQL 18.7 SQL 實測僅供回歸參考，不能代替後端 CT1～CT5 交付版與跨模組整合之正式驗收實測。

## 執行與紀錄

| 階段 | 環境與資料 | 執行與門檻 |
| --- | --- | --- |
| 文件核對 | 對照 [PRD §一～四、七](prd-srs.md)（含 §1.4 設計定案）、[設計 §一～十七](../design/cart.md)、[ADR-0015](../adr/ADR-0015-cart-without-holds-event-deduction-and-non-idempotent-add.md)、[ADR-0001](../adr/ADR-0001-naming-schema-per-module-and-boundary-enforcement.md)、[ADR-0012](../adr/ADR-0012-jooq-data-access.md)、[mercato.md §六、七、十、十一](../mercato.md)、[P0a 測試計畫 C1～C11、K19、K20、T2](../p0a-test-plan.md) | 核對 8 條 FR、5 條 NFR 及其子條件，確認每個案例可回查來源，且與 `docs/p0a-test-plan.md` 之 `C7`、`T2` 完全一致；待 CT1（`docs/api/cart-openapi.yaml`）定稿後複核欄位與錯誤範例。 |
| P0a 模組與 DB 整合（CT1～CT4） | 隔離的 PostgreSQL 18.7（Testcontainers）、正式 Flyway（`V1`＋`V2__create_cart_tables.sql`）、候選版 `cart`／`iam`／`catalog`／`inventory`（含 B3／CT2 `findStocks`）模組、Outbox／Inbox 與多實例 Relay、兩條以上獨立 DB 連線、可注入 `Clock`、不同角色與狀態測試帳號（買家、停權買家、員工）。 | 執行 CART-QA-01～16 的當期模組、HTTP API、併發鎖、事件扣減與指標部分；單靠 mock 無法驗收行鎖、唯一鍵衝突、`lock_timeout`/`statement_timeout`、Inbox 交易一致性與零 N+1。硬性預期逐項符合，失敗附缺陷與重驗證據。 |
| P0a 跨模組端到端（待模組三 B3／模組五 `ordering`） | 接入正式 `inventory.api` `findStocks`（CT2 或庫存 B4）與模組五 `ordering`（真實登入→結帳→同交易寫出 `mercato.order.created`、共用 JSON Schema 契約驗證）。 | 補驗 CART-QA-10、11、12 中需由正式 `findStocks` 與 `ordering` 端到端串接之子條件（含 `customerId == Token sub` 驗證、跨模組 JSON Schema 驗證、結帳與購物車扣減並發）。 |
| P0b 壓測與告警驗證（CT5） | 固定硬體規格、50 種 SKU 滿載基準壓測、PostgreSQL＋Grafana LGTM 全套觀測堆疊（含直方圖評估與 Dennis 建置之購物車 6 條試跑告警規則）。 | 補驗 CART-QA-16 的 50 SKU 滿載延遲（p95 < 200 ms）與 6 條 LGTM 試跑告警觸發／恢復。 |
| P1／P2 前端與演進 | 買家前台（Nuxt）購物車 CSR 畫面、訪客購物車與登入合併、多賣家分組／多幣別、以及拆服務後之遠端查詢與 Kafka 消費環境。 | 於對應階段交付時驗收 CART-QA-16 之 P1／P2 項目。 |

### 共用不變量、時間控制與紀錄紀律

1. **失敗不寫入與不預留庫存不變量**：
   - 每個 **`503 SERVICE_UNAVAILABLE` 或 `409`（`ITEM_UNAVAILABLE`／`CART_LIMIT_EXCEEDED`）** 回應之後，`mercato_cart.carts` 與 `mercato_cart.cart_items` 必須與請求前**完全相同**（首次加入被拒亦不可留下空的 `carts` 列）。
   - 所有購物車操作（`GET`、`POST`、`PUT`、`DELETE`、事件扣減）前後，`mercato_inventory.stock`、`reservation`、`reservation_line` 與 `stock_movement` 必須**零變動**，且任何購物車回應、日誌與指標皆**不得揭露 `availableQty`**。
   - 所有品項滿足 `quantity > 0`、`added_price_minor > 0`、`added_price_version >= 1`、`added_currency ~ '^[A-Z]{3}$'`，一位買家最多一台購物車（`uq_carts_buyer`）。
2. **資料隔離**：每個案例使用獨立新買家帳號與獨立 SKU 隔離資料，不依賴案例執行順序。
3. **併發斷言原則**：所有併發競態案例僅斷言不變量、合法最終狀態與單一勝出（如搶第 50 種 SKU 恰好 1 成功、1 回 `409`），不綁定哪一方必須勝出。
4. **時間控制與條件等待**：程式內的整合測試（`created_at`／`updated_at` 排序、事件重試退避時間等）**一律使用可注入的 `Clock`** 推進時間，非同步事件收斂使用 **Awaitility** 條件等待，**嚴禁使用 `Thread.sleep`** 避免偶發失敗。**適用例外**：接 Grafana LGTM 之告警驗證（CART-QA-16 試跑告警）為實際執行的服務，且 Grafana 的「持續 10 分鐘」與 5 分鐘時間窗依真實時間計算，不適用程式內可注入 `Clock`，改以真實服務觸發並等待驗證。
5. **錯誤優先序與紀錄紀律**：所有 HTTP 錯誤共用 CART-QA-14 的 RFC 9457 與優先序 `401 → 403 → 400 → 404 → 409`（`503`/`500` 不排順序；缺必填標頭／壞 JSON 同時缺權限時不斷言 `400` 與 `403` 先後，只確認未異動購物車）。每次實測記錄案例 ID、commit SHA、環境版本、測試資料識別、操作者、UTC 時間、步驟、實際值、證據位置與通過／失敗／受阻判定，並以同一 `correlationId` 串聯 HTTP、DB、事件信封與 LGTM 日誌／Trace。

### 購物車寫入與事件扣減核心流程圖

對齊 [設計 §4.1](../design/cart.md#41-加入購物車) 與 [§4.5](../design/cart.md#45-下單扣減)：

```mermaid
flowchart LR
    subgraph HTTP["買家寫入（POST / PUT）"]
        REQ["買家請求"] --> VAL["格式與單次數量檢查<br/>不符回 400"]
        VAL --> PRE["鎖外唯讀批次查<br/>catalog / inventory<br/>失敗回 503（未寫入）"]
        PRE --> AVAIL{"POST 可售檢查"}
        AVAIL -- "不可售" --> E409U["409 ITEM_UNAVAILABLE<br/>（未寫入）"]
        AVAIL -- "可售 / PUT" --> LOCK["BEGIN + 3s/5s 逾時<br/>鎖定 carts 列"]
        LOCK --> LATE["必要時鎖內補查<br/>檢查上限（超限 409 回滾）"]
        LATE --> WRITE["寫入 cart_items<br/>提交前組好回應 → COMMIT"]
        WRITE --> OK["200 完整購物車"]
    end

    subgraph EVT["訂單建立事件扣減（非同步）"]
        ORD["ordering 同交易寫出<br/>mercato.order.created"] --> RELAY["Outbox Relay<br/>mercato.order.events.v1"]
        RELAY --> CON["cart 消費者<br/>先設逾時 → Inbox 去重"]
        CON --> DLOCK["鎖定 carts 列（不建車）<br/>按購買量精準扣減<br/>扣至 <= 0 刪除列"]
        DLOCK --> DCOM["Inbox 與購物車同交易 COMMIT"]
    end
```

## 驗收案例

下列 409 名稱均指回應的業務 `code`；所有 HTTP 錯誤共用 CART-QA-14 的 RFC 9457 與優先序檢查。

<a id="cart-qa-01"></a>

### CART-QA-01 空車查詢、品項排序、回應欄位契約與不預留庫存（對應 C1、C11）

- **前提與步驟**　建立尚未建車之新買家，呼叫 `GET /api/v1/cart`（確認不建車、不查 `catalog`/`inventory`）。接著透過 `POST /api/v1/cart/items` 以可注入 `Clock` 依序於不同時間加入 3 個上架且有庫存之 SKU（並讓其中 2 個 SKU 具相同 `created_at` 以驗證次排序）；執行 `POST` 再加第 1 個 SKU、`PUT` 改第 2 個 SKU 數量、`DELETE` 移除第 1 個 SKU 後再重新 `POST` 加入；重啟應用程式後再次 `GET /api/v1/cart`。全程前後比對 `mercato_inventory` 庫存與流水表。
- **預期**　空車與已清空皆回 `200 OK`（非 `404`），內容為 `items: []`、`distinctSkuCount: 0`、`totalQuantity: 0`、`totalAmountMinor: 0`、`currency: "TWD"`、`limits: { maxDistinctSkus: 50, maxQtyPerSku: 99 }`。所有端點皆帶 `Cache-Control: no-store` 與 `X-Correlation-Id`。品項依 `created_at` 由新到舊、同時間依 `sku_id` 昇冪排序；重加既有 SKU 或 `PUT` 不改變排序位置，移除後重加視為新品項排至最前；重啟後資料仍在。回應**絕不含** `availableQty`、`cartId`、`buyerId`、`priceVersion`。全程 `mercato_inventory` 庫存、預留與流水零變動。
- **可查證據**　空車與有品項之 HTTP 回應與標頭快照、`Clock` 時間點與排序結果、重啟前後比對、庫存與流水表前後快照。

<a id="cart-qa-02"></a>

### CART-QA-02 即時狀態比對、13 種多警示並存矩陣與總金額／溢位保護（對應 C10）

- **前提與步驟**　先將 13 個上架 SKU 加入購物車，再透過 `catalog` 與 `inventory` 造出[設計 §3.1](../design/cart.md#31-警示) 的**全部 13 種組合**（涵蓋商品下架與單一規格停售兩種不可售狀態、漲價、降價、改價後改回原價、庫存足／不足／歸零／無庫存列、以及 SKU 自 `catalog` 查不到的情境 #13），呼叫 `GET /api/v1/cart` 驗證。另驗證 `catalog` 狀態恢復（補貨、重新上架）後再查 `GET`。最後於獨立測試資料以 SQL 寫入極端數量與單價使 `subtotalMinor` 或 `totalAmountMinor` 超過 `long` 上限，驗證溢位保護。
- **預期**　系統不自動刪除任何品項亦不修改數量。13 種組合之 `warnings` 內容與固定順序（`ITEM_UNAVAILABLE` → `PRICE_CHANGED` → `OUT_OF_STOCK` → `INSUFFICIENT_STOCK`）逐格完全吻合：
  - 改價後改回原價不出現 `PRICE_CHANGED`（不比較 `priceVersion`）。
  - `OUT_OF_STOCK` 與 `INSUFFICIENT_STOCK` 互斥；無庫存列視為可售為 0（`OUT_OF_STOCK`）。
  - 組合 #7～#12（已下架／停售但查得到）仍回傳名稱、目前價格與 `subtotalMinor`，並可與 `PRICE_CHANGED`、`OUT_OF_STOCK`/`INSUFFICIENT_STOCK` 並存（最多 3 種）。
  - 組合 #13（查不到 SKU）僅回 `["ITEM_UNAVAILABLE"]`（即使有庫存列亦不加其他警示），`productId`、`productTitle`、`specName`、`attributes`、`imageUrl`、`currentPriceMinor`、`currentCurrency`、`subtotalMinor` 全為 `null`（欄位必存在不省略），`addedPriceMinor`/`addedCurrency`/`quantity` 照常回傳。
  - `totalAmountMinor` **僅加總**組合 #1、#2、#4、#5（排除 `ITEM_UNAVAILABLE` 與 `OUT_OF_STOCK`；`INSUFFICIENT_STOCK` 仍以車內數量計入）；`totalQuantity` 與 `distinctSkuCount` 含全部品項。
  - 補貨與重新上架後對應警示即時消失。溢位時該品項 `subtotalMinor` 與 `totalAmountMinor` 回 `null` 並記 `ERROR` 日誌，不回 `500`、不回假最大值，買家仍可查看與移除。
- **可查證據**　13 種組合逐格比對表、恢復前後回應 JSON、溢位情境回應與 `ERROR` 日誌。

<a id="cart-qa-03"></a>

### CART-QA-03 加入購物車（`POST`）、不可售拒絕、缺貨可加車與基準價只往前走（對應 C6、C8、C9）

- **前提與步驟**　對以下 6 類 SKU 呼叫 `POST /api/v1/cart/items`：(1) 草稿商品（`DRAFT`）、(2) 已下架商品（`INACTIVE`）或封存（`ARCHIVED`）、(3) 單一停售 SKU（`INACTIVE`）、(4) 不存在的 SKU、(5) 上架但可售庫存為 0（或無庫存列）、(6) 上架且 `0 < availableQty < quantity`。接著對已加入之 SKU 執行：重送完全相同的 `POST`；改價（漲價與降價）後先 `GET` 再重送 `POST`；使用併發屏障模擬兩個裝置同時 `POST`，讓較早讀到舊價（`priceVersion = 4`）的請求比讀到新價（`priceVersion = 5`）的請求更晚寫入資料庫。另測 `POST` 同時命中「不可售」與「超過上限」。
- **預期**　(1)～(4) 一律回 `409 ITEM_UNAVAILABLE`（`details.items: [{ skuId }]`），資料庫零寫入（首次加入不留空車）；同時不可售又超限時優先回 `409 ITEM_UNAVAILABLE`。(5)、(6) 允許加入並於回應立即帶出 `OUT_OF_STOCK`／`INSUFFICIENT_STOCK` 警示，且零庫存預留。重送相同 `POST` 逐次累加（非冪等，符合 ADR-0015）。改價後再次 `POST` 時數量累加且 `added_price_minor`、`added_currency`、`added_price_version` 一併更新為最新價，原本的 `PRICE_CHANGED` 警示消除。較舊版本較晚寫入時數量正確累加，且基準價維持較新版本不被蓋回舊價。
- **可查證據**　6 類 SKU HTTP 回應與 DB 前後快照、重送累加紀錄、版本單調遞增併發測試結果。

<a id="cart-qa-04"></a>

### CART-QA-04 修改數量（`PUT`）精確設定、保留基準價與已下架品項修改（對應 C1、C6、C9、T2）

- **前提與步驟**　準備尚無購物車之買家與已有品項之買家。呼叫 `PUT /api/v1/cart/items/{skuId}` 測試：(1) 尚無購物車或 SKU 不在本人車內（含傳入超過上限之 `quantity = 200`）；(2) 車內既有品項在改價（漲／降價）出現 `PRICE_CHANGED` 後執行 `PUT` 改數量並重送相同 `PUT`；(3) 車內品項被後台下架或停售後執行 `PUT` 改數量；(4) SKU 在 `PUT` 鎖外查詢與取得行鎖之間被另一裝置 `DELETE` 移除。
- **預期**　(1) 與 (4) 皆回 `404 NOT_FOUND`（對齊 `docs/p0a-test-plan.md` `T2`；`PUT` 超過上限判斷排在 `404` 之後，且不隱式建車或新增品項）。(2) 更新為精確數量，重送相同 `PUT` 結果不變；`added_price_minor`、`added_currency`、`added_price_version` **完全不變**，`PRICE_CHANGED` 警示持續存在。(3) 已下架／停售品項允許 `PUT` 修改數量，回 `200 OK` 且保留基準價並帶出 `ITEM_UNAVAILABLE` 等對應警示（對齊 `T2`）。
- **可查證據**　各情境 HTTP 狀態與回應 JSON、DB `added_price_*` 前後比對、跨裝置併發移除之 `404` 紀錄。

<a id="cart-qa-05"></a>

### CART-QA-05 移除單一品項與清空整車（`DELETE` `204` 冪等且不依賴 `catalog`/`inventory`）（對應 C1、C6、T2）

- **前提與步驟**　分別於「尚無購物車」、「車內無此 SKU」、「車內有此 SKU」狀態呼叫 `DELETE /api/v1/cart/items/{skuId}` 並重送一次；於「尚無購物車」、「空車」、「多品項車」狀態呼叫 `DELETE /api/v1/cart` 並重送一次。傳入不合法格式之 `skuId` 呼叫單品刪除。最後注入 `catalog` 與 `inventory` 同時故障（丟例外／中斷），再次執行單品移除與清空整車，並計算呼叫 `findSkus`／`findStocks` 次數。
- **預期**　所有合法刪除與清空（含無車、無此 SKU、空車、重送）皆冪等回 **`204 No Content`**（無回應內容，對齊 `T2`），帶 `Cache-Control: no-store` 與 `X-Correlation-Id`，且不自動建立 `carts` 列；目標品項或全部品項確實刪除且更新 `carts.updated_at`。非法 `skuId` 回 `400 INVALID_REQUEST`。`catalog`／`inventory` 故障期間 `DELETE` 照常回 `204`，呼叫 `findSkus` 與 `findStocks` 次數皆為 **0 次**。
- **可查證據**　各狀態 `DELETE` 回應與標頭、重送紀錄、依賴故障期間操作結果與呼叫計數。

<a id="cart-qa-06"></a>

### CART-QA-06 輸入格式驗證、單次數量上限與雙上限（50 SKU／99 件）邊界（對應 C7）

- **前提與步驟**　對 `POST` 與 `PUT` 逐一測試非法輸入：`quantity` 為 `0`、`-1`、`1.0`、`1e0`、`1.5`、`"1"`、`true`、`null`、超過 `int` 上限（`2147483648`）；`skuId` 依參數位置分開測試——`POST`（Request Body）測空字串、含空白／斜線（`/`）／非法符號、65 字元，路徑參數（`PUT` 與單品 `DELETE`）改用可到達端點之非法值（如含點號 `sku.bad`、URL 編碼空白 `sku%20bad`、65 字元，不以空字串或未編碼斜線測路徑端點之 `400`）；請求 body 夾帶多餘欄位（`buyerId`、`cartId`、`priceMinor`）。再測試預設上限（`max-distinct-skus = 50`、`max-qty-per-sku = 99`）：
  1. `POST` 單次 `1`、`99`、`100`；既有 60 件再 `POST` 39 件（達 99）與再 `POST` 1 件（達 100）；既有 60 件再 `POST` 50 件。
  2. 車內已有 49 種 SKU，加入第 50 種（成功）與第 51 種（拒絕）；50 種時對**既有** SKU 累加至 99 件。
  3. `PUT` 對既有 60 件設為 `1`、`99`、`100`；驗證系統設定超出允許範圍（`max-distinct-skus` 非 `1..100` 或 `max-qty-per-sku` 非 `1..999`）時應用啟動失敗。
- **預期**　所有非法格式、非嚴格 JSON 整數、`<= 0` 或單次 `> 99`（`POST` 及 `cur <= 99` 時之 `PUT`）一律回 `400 INVALID_REQUEST`，**不寫 `ERROR` 日誌**，購物車不變；多餘欄位被忽略。累加超過 99 件回 `409 CART_LIMIT_EXCEEDED`（`details: { limitType: "QTY_PER_SKU", limit: 99, current, skuId }`）；新增第 51 種回 `409 CART_LIMIT_EXCEEDED`（`details: { limitType: "DISTINCT_SKUS", limit: 50, current: 50, skuId }`）；50 種時既有 SKU 仍可累加至 99 件。設定越界時應用啟動失敗。
- **可查證據**　輸入邊界矩陣、HTTP 400／409 `details` JSON、日誌等級檢核、啟動失敗紀錄。

<a id="cart-qa-07"></a>

### CART-QA-07 調低容量上限後的相容保護（獨立上限、`POST`/`PUT`/`DELETE` 完整矩陣）（對應 C7）

- **前提與步驟**　對齊 [設計 §3.3](../design/cart.md#33-上限) 與 `docs/p0a-test-plan.md` `C7`：先在預設上限下建立初始購物車（共 5 種不同 SKU，其中 SKU-A 為 60 件、SKU-B 為 10 件），再將設定調低為 `max-distinct-skus = 3`、`max-qty-per-sku = 20` 並重啟。**下列第 2～4 項的每一子項（每一格）皆先還原成此初始購物車（5 種 SKU、SKU-A 60 件、SKU-B 10 件）後再執行**，確保前置狀態獨立自洽：
  1. `GET /api/v1/cart`：確認舊品項與數量完整保留，`limits` 反映新值 `{ maxDistinctSkus: 3, maxQtyPerSku: 20 }`。
  2. **種類已超標（5 > 3）**：(a) `POST` 新增第 6 種 SKU；(b) `POST` 對既有 SKU-B（10 件）加 5 件（總 15 ≤ 20）；(c) `PUT` 將 SKU-B 由 10 調高至 20；(d) `PUT` 將 SKU-B 由 10 調高至 25（`cur <= M` 且 `q > M`）。
  3. **單品件數已超標（SKU-A 60 > 20）**：(a) `PUT` 將 SKU-A 由 60 調降為 40（仍 > 20）；(b) `PUT` 將 SKU-A 維持為 60（`q == cur`，仍 > 20）；(c) `PUT` 將 SKU-A 由 60 調降為 15（≤ 20）；(d) `PUT` 將 SKU-A 由 60 調高為 61（`cur > M` 且 `q > cur`）；(e) `POST` 對 SKU-A（60 件）再加 1 件。
  4. **清理操作**：`DELETE` 移除單一超標品項（SKU-A）與清空整車。
- **預期**　兩種上限各管各的：
  - 舊內容完整保留不自動刪改。
  - 種類超標時：(a) 新增第 6 種回 `409 CART_LIMIT_EXCEEDED`（`DISTINCT_SKUS`）；(b)(c) 既有 SKU-B 在新件數上限 20 內**允許增加**（`200`）；(d) SKU-B 原數量 `10 <= 20` 但 `PUT` 設 25 回 `400 INVALID_REQUEST`。
  - 件數超標時：(a)(b)(c) `PUT` 調低或維持（即使結果仍大於新上限 20）皆回 `200 OK`；(d)(e) 對已超標 SKU-A 執行 `PUT` 調高或 `POST` 累加皆回 **`409 CART_LIMIT_EXCEEDED`（`QTY_PER_SKU`）**，購物車不變。
  - `DELETE` 單品移除與清空整車均正常回 `204`。
- **可查證據**　降限前後 DB 快照、逐格請求與 HTTP 狀態／`details` 對照表。

<a id="cart-qa-08"></a>

### CART-QA-08 同帳號多裝置併發建車、累加不遺失更新與第 50 種／第 99 件競態（對應 C2、C4、C5、C7）

- **前提與步驟**　透過真實連接埠（非 `MockMvc`）與併發屏障（barrier）針對同一買家執行：
  1. **併發首次建車（C2）**：尚無購物車之新買家同時送出 20 個首次 `POST` 請求；另以獨立 DB 連線模擬先到建車者回滾後、後到者接手建車。
  2. **併發累加不遺失更新（C4）**：同一 SKU 併發 `POST` 50 次（每次 1 件）；另同時加入 50 種不同 SKU。
  3. **操作交錯（C5）**：以 barrier 強制「`PUT` 與 `POST`」、「`DELETE`（單品／清空）與 `POST`」、「兩個不同數量的 `PUT`」各自跑兩種先後順序，再補 100 輪隨機併發。
  4. **第 50 種 SKU 與第 99 件競態（C7）**：車內 49 種 SKU 時，10 個連線同時加入 10 個不同新 SKU；車內某 SKU 已有 90 件時，10 個連線同時各 `POST` 5 件。
- **預期**　(1) 僅建立 1 台購物車，零 `23505`／`5xx`，先到回滾時後到正常完成。(2) 同一 SKU 數量恰好 50，50 種不同 SKU 全部在車內。(3) 兩兩交錯結果必等於其中一種合法序列順序，絕不出現第三種結果或殘留列，兩 `PUT` 以最後提交者為準。(4) 第 50 種搶位恰好 1 筆 `200`、9 筆 `409 CART_LIMIT_EXCEEDED`（`DISTINCT_SKUS`），車內恰好 50 種；第 99 件競態恰好 1 筆 `200`（達 95 件）、9 筆 `409 CART_LIMIT_EXCEEDED`（`QTY_PER_SKU`），絕不突破上限。
- **可查證據**　各組併發統計報表、HTTP 狀態分布、DB `carts` 與 `cart_items` 最終快照。

<a id="cart-qa-09"></a>

### CART-QA-09 鎖內補查（Late Lookup）、3s 等鎖／5s 單句／10s 交易逾時與 `503` 不寫入保證

- **前提與步驟**　
  1. **鎖內補查**：利用 barrier 讓請求 A 完成鎖外讀取後暫停於取鎖前，此時另一裝置請求 B 加入一個新 SKU（或以更新的 `priceVersion` 加入同一個 SKU）並提交，接著放行請求 A。另在請求 A 進入鎖內補查時注入：(a) 補查失敗（`catalog`/`inventory` 拋例外）、(b) 目標 SKU 於補查時已下架。
  2. **3 秒 `lock_timeout`**：以獨立 DB 連線對目標買家的 `carts` 列（以及首次建車之唯一鍵衝突情境）持鎖不放，分別發起 `POST`、`PUT`、`DELETE`（單品／清空）與事件扣減消費。
  3. **5 秒 `statement_timeout` 與 10 秒整筆交易上限**：注入寫入交易內單句 SQL 延遲 > 5 秒，以及多步累計 > 10 秒；釋放鎖／恢復後重送原 `POST`。
- **預期**　(1) 正常鎖內補查後，請求 A 回應含全部最新品項且無錯誤 `PRICE_CHANGED` 警示，`mercato_cart_late_lookups_total` 遞增 1；補查失敗時交易回滾、回 `503 SERVICE_UNAVAILABLE` 且零寫入；目標 SKU 已下架時交易回滾、回 `409 ITEM_UNAVAILABLE` 且零寫入。(2) 等鎖逾 3 秒時 HTTP 寫入回 `503 SERVICE_UNAVAILABLE`、零寫入、遞增 `mercato_cart_lock_timeouts_total{operation}`，連線設定於交易結束後復原；事件扣減等鎖逾 3 秒遞增 `operation="deduct"` 並由 Relay 自動重試，鎖釋放後收斂。(3) 單句超 5 秒或交易超 10 秒整筆回滾，數量維持原值；恢復後重送 `POST` 恰好只加一次。
- **可查證據**　barrier 時序與補查回應、等鎖逾時耗時與 `55P03` 紀錄、各操作 `503` 前後 DB 比對、重試成功快照。

<a id="cart-qa-10"></a>

### CART-QA-10 批次查詢零 N+1（含 `inventory.api` `findStocks`）與依賴故障降級 `503`

- **前提與步驟**　建立滿載 50 種不同 SKU 之購物車，掛載呼叫計數器分別執行 `GET /api/v1/cart`、`POST`、`PUT`、`DELETE`（單品／清空）與空車 `GET`。對 `inventory.api` 之 `findStocks(Collection<String> skuIds)` 驗證：空集合回空清單、含無庫存列 SKU 時不列出（購物車視為 0）、不取得 `stock` 列鎖（另一連線持 `stock` 寫鎖時呼叫不被阻塞）。最後分別對 `GET`、`POST`、`PUT` 注入 `catalog.api` 失敗（含 `IllegalArgumentException`）與 `inventory.api` 失敗。
- **預期**　50 種 SKU 下，`GET`/`POST`/`PUT` 正常路徑呼叫 `findSkus` 與 `findStocks` **各恰好 1 次**（零 N+1）；空車 `GET` 與 `DELETE` 皆為 **0 次**。`findStocks` 不受 `stock` 列鎖阻塞。任一依賴失敗一律回 **`503 SERVICE_UNAVAILABLE`**（不可被共用處理器誤轉為 `400`，亦不可靜默誤判為 `OUT_OF_STOCK` 或 `ITEM_UNAVAILABLE`），遞增 `mercato_cart_dependency_failures_total{dependency,operation}`，且 `POST`/`PUT` 零資料庫寫入、恢復後重送只生效一次。
- **可查證據**　各端點 `findSkus`/`findStocks` 呼叫次數表、持鎖讀取耗時、依賴失敗 HTTP 503 與指標快照。

<a id="cart-qa-11"></a>

### CART-QA-11 訂單建立事件（`mercato.order.created`）精準扣減、冪等與併發交錯（對應 K19、K20、T2）

- **前提與步驟**　透過 Outbox 投遞 `mercato.order.events.v1`（`eventType = "mercato.order.created"`、`schemaVersion = 1`，consumer group `cart`）驗證（CT4 以符合契約事件實測，待模組五 `ordering` 交付後補驗真實結帳端到端）：
  1. **精準扣減（K19）**：買家車內原 SKU-1 有 2 件（與未勾選之 SKU-X 1 件），結帳買 SKU-1 共 2 件，於扣減送達前分別執行 5 種情境：(a) SKU-1 再加 3 件（成 5 件）、(b) 加入新 SKU-2、(c) 把 SKU-1 改成 1 件、(d) 移除 SKU-1、(e) 移除 SKU-1 後重新加入 3 件；另測買家根本沒有購物車。
  2. **冪等與雙 Relay 併發（K20）**：同一 `eventId` 併發投遞 2 次再重送 1 次；另驗證 `mercato.order.events.v1` 上其他訂單事件（如逾時、取消）。
  3. **與買家併發寫入**：以 barrier 讓扣減（5 − 2）與買家裝置 `POST`（+3）同時執行。
- **預期**　(1) 5 種情境依序為：剩 3 件（原基準價與排序不變）；SKU-2 與未勾選 SKU-X 完整保留；扣至 ≤ 0 直接刪除該列（無 0 或負數列）；無錯誤略過；剩 1 件（扣減只看數量）。無購物車時不建車、視為成功並遞增 `mercato_cart_deductions_total{result="nothing_to_deduct"}`；有扣減遞增 `result="deducted"`。(2) 3 次投遞僅扣減 1 次，Inbox 僅 1 筆紀錄，重複投遞不重複計數；其他訂單事件一律略過視為成功，**絕不將品項放回購物車**。(3) 扣減與加入序列化執行，最終恰好 `5 - 2 + 3 = 6` 件，零遺失更新。全程不碰 `mercato_inventory`。
- **可查證據**　K19 五情境前後 DB 快照、Inbox 紀錄與指標、併發序列化結果、待補之模組五真實結帳端到端證據。

<a id="cart-qa-12"></a>

### CART-QA-12 事件扣減異常、壞訊息 `FAILED`、人工重送（`replay`）與 `customerId` 跨模組契約（對應 K20）

- **前提與步驟**　
  1. **不可重試壞訊息**：對 `mercato.order.events.v1` 投遞 `mercato.order.created` 之各種壞內容：無法解析 JSON、不支援之 `schemaVersion`（如 `2`）、缺少或空 `customerId`（或超過 128 字元）、空 `items`、非法 `skuId`、`quantity <= 0`。
  2. **暫時性錯誤與 `replay`**：注入 DB 錯誤使扣減失敗並回滾（驗證 Inbox 與 `cart_items` 同時回滾），放任重試 5 次（1、2、4、8、16 秒，以可控 `Clock` 推進）轉為 `FAILED`；同時投遞另一筆不同 `checkoutId` 之正常扣減事件。排除故障後，分別以 `OPS_ADMIN` 與 `SUPER_ADMIN` 呼叫 `POST /api/v1/admin/outbox/{eventId}/replay`，以 Awaitility 等待收斂。
  3. **跨模組契約（待模組五）**：以 `mercato-core/contracts/json-schema/` 共用 JSON Schema 同時驗證 `ordering` 產出與 `cart` 消費；真實買家登入 → 結帳 → 驗證事件 `data.customerId` 等於買家 Token 的 `sub`（非 `cus_` 編號）且購物車確實扣減。
- **預期**　(1) 壞訊息拋 `NonRetryableEventException` 首次即轉 `FAILED`（不重試）、無 Inbox 紀錄，遞增 `mercato_cart_deduction_failures_total{reason="invalid_event"}` 與 `mercato_outbox_failed_total{topic="mercato.order.events.v1"}`。(2) 暫時錯誤首次加 5 次重試後轉 `FAILED`（`reason="error"`），回滾後無 Inbox 殘留；其他 `checkoutId`（含同一買家另一筆結帳）照常扣減不受阻擋；`OPS_ADMIN` 呼叫 `replay` 回 `403 FORBIDDEN`，`SUPER_ADMIN` 呼叫 `replay` 成功且事件恰好扣減 1 次。(3) 跨模組驗證 `customerId == sub` 且契約相符；另確認設計 §5.4 記載之同 `checkoutId` 分區影響於模組五／六設計（Q1）定案後無阻塞退款風險。
- **可查證據**　壞訊息與重試 `FAILED` Outbox 紀錄、另一分區正常執行紀錄、兩角色 `replay` 回應、JSON Schema 驗證與跨模組端到端紀錄。

<a id="cart-qa-13"></a>

### CART-QA-13 買家權限（`ROLE_BUYER` / `cart:own:manage`）、跨帳號／跨 Realm 隔離與零審計驗證（對應 C1、C3）

- **前提與步驟**　以 6 類身分呼叫全部 5 支 `/api/v1/cart/**` 端點：(1) 未登入／無效／過期／簽章錯誤 Token；(2) 持 `mercato-staff` Token 之 `OPS_ADMIN`、`SUPER_ADMIN`；(3) 缺 `cart:own:manage` 權限點之買家 Token；(4) 停權／非 `ACTIVE` 買家（分別於 `mercato.security.authorization-source=database` 與預設 `token` 模式測試）；(5) 買家甲與買家乙同時操作同一 SKU，買家乙嘗試 `PUT`／`DELETE` 買家甲車內品項、並於請求 body／query 塞入買家甲的 `buyerId` 或 `cartId`。操作後查驗 `mercato_iam.audit_logs`。
- **預期**　(1) 一律 `401 UNAUTHENTICATED`；(2)(3) 一律 `403 FORBIDDEN`（跨 Realm 員工 Token 於進入購物車前即阻擋）；(4) `database` 模式即時回 `403 ACCOUNT_NOT_ACTIVE`（`token` 模式最慢於 Access Token 到期後失效）；(5) 兩位買家資料完全隔離，body／query 的 `buyerId`/`cartId` 無效（身分僅取自 `ActorContext.requirePermission` 的 `subjectId()`），買家乙對不在自己車內（但在買家甲車內）的 SKU 呼叫 `PUT` 回 `404 NOT_FOUND`、呼叫 `DELETE` 冪等回 `204` 且不影響買家甲。所有購物車買家操作**不寫入** `mercato_iam.audit_logs`。
- **可查證據**　6 類身分 × 5 端點權限矩陣、跨帳號隔離前後 DB 快照、Keycloak 整合測試結果、`audit_logs` 零新增證明。

<a id="cart-qa-14"></a>

### CART-QA-14 RFC 9457 錯誤契約、優先序（`401 → 403 → 400 → 404 → 409`）與提交中斷 `500`

- **前提與步驟**　逐一觸發 5 支端點所有錯誤（`400`、`401`、`403`、`404`、`409 ITEM_UNAVAILABLE`、`409 CART_LIMIT_EXCEEDED`、`503`、`500`），以及多錯誤同時成立之組合：(a) 未登入＋非法數量；(b) 員工 Token＋非法數量；(c) 非法 `skuId`＋不在車內（`PUT`）；(d) 缺必填標頭／壞 JSON 同時缺權限點；(e) `PUT` 數量 > 上限且 SKU 不在車內；(f) `POST` 同時不可售且超過上限；(g) 模擬 `COMMIT` 提交當下資料庫連線中斷。
- **預期**　所有錯誤皆為 `application/problem+json`，含 `code`、`correlationId`（不合法入參改自動產生）、`Cache-Control: no-store`，且 `500` 不洩漏內部細節。優先序嚴格遵守 **`401 → 403 → 400 → 404 → 409`**，例外與補充規則如下：
  - `503` 與 `500` **不排順序**，在哪一步故障就在哪一步回應。
  - 缺必填標頭或壞 JSON 且同時缺權限點時，框架可能先回 `400`，此組合**不斷言 `400` 與 `403` 先後**，只確認未異動購物車。
  - `PUT` 數量 > 上限但格式為合法正整數且 SKU 不在車內時，先回 `404 NOT_FOUND`（因需先查原數量）；非法格式（如 `0`、`"1"`）仍優先回 `400`。
  - `POST` 同時不可售且超過上限時，先回 `409 ITEM_UNAVAILABLE`。
  - 提交當下連線中斷回 **`500 INTERNAL_ERROR`**，**絕不可回 `503 SERVICE_UNAVAILABLE`**（避免前端誤判為未寫入而自動重送導致重複累加）。
- **可查證據**　逐錯誤與多錯誤組合 RFC 9457 回應對照表、提交中斷注入測試紀錄。

<a id="cart-qa-15"></a>

### CART-QA-15 資料模型約束（V2 Migration）、注入 `Clock` 與模組邊界（`arch-tests`）

- **前提與步驟**　於全新 PostgreSQL 18.7 依序套用 `V1` 與 `V2__create_cart_tables.sql`，直接對 `mercato_cart` 驗證資料庫約束：重複 `buyer_id`、重複 `(cart_id, sku_id)`、`quantity <= 0`、`added_price_minor <= 0`、`added_price_version < 1`、非法 `added_currency`（如 `twd`、`TW`）、缺少 `created_at`/`updated_at`、指向不存在 `cart_id` 之品項、以及刪除 `carts` 觸發 `ON DELETE CASCADE`。檢視全部 SQL 與程式碼確認無 `NOW()`/`CURRENT_TIMESTAMP`，所有時間皆由注入 `Clock` 傳入。執行 `arch-tests/`（ArchUnit＋Spring Modulith）並以無 `mercato_catalog`/`mercato_inventory` 寫權限與跨 Schema 檢視驗證。
- **預期**　非法資料分別遭 `23505`、`23514`、`23502`、`23503` 拒絕；`carts` 與 `cart_items` 無種類／件數上限 CHECK（保留調低上限舊資料）、無額外排序索引、無跨 Schema FK／JOIN／View。所有時間欄位值精準等於注入 `Clock` 之 UTC 時間。`arch-tests/` 全綠：`CartModuleApi` 維持空邊界標記（無對外方法）、`cart → iam/catalog/inventory` 無循環依賴、`cart` 與 `ordering` 互不依賴程式碼。
- **可查證據**　Flyway 執行紀錄、DB 約束錯誤碼矩陣、`Clock` 時間比對、CI `arch-tests` 報表。

<a id="cart-qa-16"></a>

### CART-QA-16 可觀測性指標、LGTM 試跑告警與後續階段驗收（P0b／P1／P2）

- **前提與步驟**　分為三階段執行：
  1. **模組內指標與日誌／Trace（CT3～CT4 可測）**：檢查應用啟動時全部購物車計數器初始以 0 註冊；依序觸發 3 種 `409` 拒絕、`catalog`/`inventory` 失敗（`view`/`add`/`update`）、各操作等鎖逾時、鎖內補查、事件扣減（`deducted`／`nothing_to_deduct`／重複投遞）、壞訊息與暫時失敗，核對 `/actuator/prometheus`、Loki 日誌與 Tempo Trace。
  2. **LGTM 6 條試跑告警與 P0b 壓測（CT5／待 Dennis 建置 Grafana 購物車告警規則）**：於實際服務＋Grafana LGTM 環境觸發並驗證全部 6 條試跑告警（扣減失敗、依賴故障 5 分鐘 ≥ 10、5xx 比率 > 1% 且請求數 ≥ 100、等鎖逾時 5 分鐘 ≥ 5、延遲 p95 > 200 ms 持續 10 分鐘、拒絕尖峰任一 `reason` 5 分鐘 ≥ 100），其中持續時間條件以真實服務與真實等待驗證（不適用程式內 `Clock`）；並於固定硬體執行 50 種 SKU 滿載查詢與寫入延遲壓測（含 `http_server_requests_seconds` 直方圖開銷評估）。
  3. **P1／P2 演進**：
     - **P1 前台購物車 SPA（Nuxt）**：依 `warnings` 顯示（最多 3 種並存、絕不顯示「剩 N 件」）、查不到 SKU 固定提示與移除按鈕、無法購買／缺貨不計入總額、加入按鈕送出後停用、收到 `500`／連線中斷／逾時／無 `code` 之 `502`/`503`/`504` 時先 `GET` 比對數量不自動重送 `POST`、剛下單後不假設購物車立刻清空。
     - **P1 訪客購物車與登入合併**：`guest_token` 雜湊、`buyer_id` 與訪客識別二擇一 CHECK、固定鎖順序合併（沿用 `POST` 累加、上限與基準價規則）、合併後刪除與過期清理。
     - **P2 多賣家、多幣別與拆服務**：`catalog` 回填 `sellerId` 分組顯示與跨賣家拆單多事件扣減；多幣別（`added_currency`）；拆服務後以放鎖重試（最多 2 次，失敗回 `503`）取代鎖內補查、遠端逾時與熔斷、以及 Kafka 獨立 consumer offset 不阻擋 `payment`。
- **預期**　全部指標啟動以 0 註冊、成功類計數於提交後才遞增、重複投遞不計，且**不含** `buyerId`/`cartId`/`skuId`/`productId`/`orderId` 等高基數標籤：
  - `mercato_cart_rejections_total{reason}`（`item_unavailable`、`distinct_skus`、`qty_per_sku`）
  - `mercato_cart_dependency_failures_total{dependency,operation}`（`catalog`/`inventory`；`view`/`add`/`update`）
  - `mercato_cart_lock_timeouts_total{operation}`（`add`、`update`、`remove`、`clear`、`deduct`）
  - `mercato_cart_late_lookups_total`、`mercato_cart_deductions_total{result}`（`deducted`、`nothing_to_deduct`）、`mercato_cart_deduction_failures_total{reason}`（`invalid_event`、`error`）、`mercato_outbox_failed_total{topic="mercato.order.events.v1"}`。
  Loki／Tempo 可依 `correlationId` 與 `traceparent`（含事件信封值）串聯完整事件鏈；6 條試跑告警正確觸發與恢復；P0b 50 SKU 滿載 p95 < 200 ms；P1／P2 各階段不破壞 P0 一致性與不預留保證。
- **可查證據**　`/actuator/prometheus` 快照、Loki／Tempo 關聯查詢、Grafana 告警截圖、P0b 壓測報告、P1／P2 畫面錄影與實測紀錄。

## 規格差異與依據

1. **與 `docs/p0a-test-plan.md` `C7`、`T2` 同步定案**：
   - `C7`：依 [設計 §3.3](../design/cart.md#33-上限)，兩種上限各管各的；調低設定後，種類超標禁止新增不同 SKU（`409 CART_LIMIT_EXCEEDED`）但既有 SKU 仍可在件數上限內增加；單品件數超標允許 `PUT` 調低／維持（即使仍大於新上限）與 `DELETE` 移除／清空，但禁止再增加（`POST` 累加或 `PUT` 調高皆回 `409 CART_LIMIT_EXCEEDED`；原數量未超標而 `PUT` 調高超限則回 `400 INVALID_REQUEST`）。對應 CART-QA-06、07。
   - `T2`：依 [設計 §4.2、§4.4、§4.5、§16.1](../design/cart.md#161-與其他文件的差異)，不在本人車內的規格 `PUT` 回 `404 NOT_FOUND`、`DELETE` 或清空空車冪等回 `204 No Content`（不查 `catalog`/`inventory`）、已下架／停售品項允許 `PUT` 改數量並保留基準價與對應警示；下單扣減改由訂單建立事件 `mercato.order.created`（`mercato.order.events.v1`）觸發，透過 Inbox 去重保證冪等並按數量精準扣減（保留未勾選、多裝置新加與超額數量）。對應 CART-QA-04、05、11、12。
2. **不回傳庫存數量與 `DELETE` 回 `204`**：依 [PRD §1.4](prd-srs.md#14-設計定案sasd-補註) 與 [設計 §七](../design/cart.md#七api)，`availableQty` 僅供 `cart` 內部計算警示，絕不出現在回應、日誌或指標；`DELETE` 一律回 `204 No Content` 且不查詢 `catalog`/`inventory`。
3. **扣減僅走事件且無同步介面**：依 [ADR-0015](../adr/ADR-0015-cart-without-holds-event-deduction-and-non-idempotent-add.md) 與 [設計 §1.2、§5.3](../design/cart.md#53-訂單建立事件)，`CartModuleApi` 維持空邊界標記，事件 `data.customerId` 之值定為買家 Token 的 `sub`（不另設 `cus_` 編號）。
4. **擱置 PR #23 差異提醒**：後端依 [設計 §12.4](../design/cart.md#124-建議) 從 `main` 重新開分支實作時，不可照抄 PR #23 的 N+1 逐筆 `findStock`、持鎖查 `catalog`、回傳 `availableQty`、`DELETE` 回 `200`、以及與 §3.3 相牴觸的降限檢查；上述項目皆已納入 CART-QA-01、05、07、09、10 強制把關。
