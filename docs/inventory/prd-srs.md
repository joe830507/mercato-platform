# 模組三：庫存管理（Inventory）PRD & SRS

> **文件用途**：作為 `mercato` 模組三「庫存管理（`inventory`）」的產品需求（PRD）與軟體需求規格（SRS）單一事實來源（SSOT），供架構設計（SA/SD）、介面規格（UI）、後端實作（API/DB）、測試追蹤矩陣（RTM）與維運告警基線直接參照。
> **依據文件**：[`mercato.md`](../mercato.md) v1.5.1、[`ADR-0001`](../adr/ADR-0001-naming-schema-per-module-and-boundary-enforcement.md)、[`ADR-0003`](../adr/ADR-0003-postgresql-conditional-update-for-inventory.md)、[`ADR-0005`](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md)、[`ADR-0012`](../adr/ADR-0012-jooq-data-access.md)、[`docs/iam/prd-srs.md`](../iam/prd-srs.md)、[`docs/catalog/prd-srs.md`](../catalog/prd-srs.md)
> **所屬模組**：`inventory`（PostgreSQL Schema：`mercato_inventory`）
> **版本與狀態**：v1.0（2026-12-31）— 已納入業主核定之模組三 A + B + C 節需求決議，待 SA/SD 階段完成既有資產與擱置 PR 收斂
> **關聯既有設計文件**：[`docs/design/inventory.md`](../design/inventory.md)（待 SA/SD 對齊更新）
> **需求編號空間**：功能需求 `INV-FR-001` ～ `INV-FR-009`、非功能需求 `INV-NFR-001` ～ `INV-NFR-005`

---

## 一、文件資訊、需求編號與階段範圍

### 1.1 專案階段與實作邊界

本規格依 `mercato` 階段路線圖明確切分 **P0** 與 **P1／P2** 之實作範圍與預留邊界，確保 P0 交易核心具備嚴格防超賣、不可竄改帳本與明確併發仲裁能力，同時為後續多倉、多賣家與補貨提醒預留演進空間。

| 階段 | 定位 | 本模組（`inventory`）涵蓋範圍 |
| :--- | :--- | :--- |
| **P0（本階段實作）** | 核心防超賣帳本與後台人工調帳 | 單倉模型（每個 SKU 一筆庫存列，不含 `warehouse_id`）；PostgreSQL 條件式原子更新防超賣；預留（Reserve）／確認扣減（Commit）／逾時或未付款釋放（Release）／已付款後取消回補（Restock）之嚴格前置狀態 CAS 仲裁；全有或全無（All-or-Nothing）多品項預留並一次回報所有缺貨 SKU；依 `sku_id` 昇冪排序防死鎖與重複 SKU 拒絕；Append-only 庫存異動流水帳＋資料庫 Trigger 防刪改；後台 Delta 制人工庫存調整（限 `OPS_ADMIN`／`SUPER_ADMIN`，強制 `Idempotency-Key` 與 `reason`）；既有公開可售查詢（`GET /api/v1/inventory/availability`，已於模組二 H1 實作）；數值邊界硬上限防護 |
| **P1（營運體驗擴充）** | 預警與補貨輔助 | 安全庫存門檻設定與低庫存自動補貨提醒（P1／P2 視排程落地）；後台庫存管理與流水帳查詢 SPA 介面 |
| **P2（多倉與多賣家平台化）** | 分倉履約、賣家自助與海量歸檔 | 多倉與多賣家分倉履約（引入 `warehouse_id` 與分倉扣減策略）；賣家與倉儲角色（`SELLER_OWNER`／`SELLER_STAFF`／`WAREHOUSE`）自助調帳並依 `seller_id` 隔離；庫存異動流水帳採時間分區表並以 `DETACH PARTITION` 定期歸檔 |

### 1.2 需求編號索引（供 QA RTM 與 SA/SD 參照）

#### 功能需求（Functional Requirements）

| 需求編號 | 名稱 | P0 範圍 | P1 / P2 預留 |
| :--- | :--- | :--- | :--- |
| `INV-FR-001` | 庫存帳本結構與單倉模型 | 每 SKU 維護 `available_qty` 與 `reserved_qty`（皆 `>= 0`），總在庫 = `available_qty + reserved_qty`；單倉模型（每 SKU 一筆庫存列，無 `warehouse_id`） | P2：多倉與多賣家分倉履約（引入 `warehouse_id`） |
| `INV-FR-002` | 新 SKU 初始庫存 | 模組二新建 SKU 時預設初始化為 `available_qty = 0, reserved_qty = 0`（預設缺貨），須由營運透過後台人工調帳入庫後才可售 | P2：支援賣家於自有商品建檔後依權限入庫 |
| `INV-FR-003` | 預留時機、TTL 與全有或全無（All-or-Nothing） | 加入購物車不預留；結帳建立訂單時由前端帶 `Idempotency-Key` 給 `ordering` 綁定 `checkout_id` 再呼叫預留；預設 TTL **15 分鐘**逾時自動釋放；多品項任一缺貨即整筆不預留且**一次完整回報所有缺貨 SKU 清單** | P2：依商品類型（如限時票券）支援可配置預留 TTL |
| `INV-FR-004` | 預留狀態機與前置狀態條件更新仲裁 | 以 `checkout_id` 識別：`RESERVED` → `COMMITTED`（`reserved -= n`）或 `RELEASED`（`reserved -= n, available += n`）；`COMMITTED` → `RESTOCKED`（`available += n`）；所有狀態更新 SQL 必帶 `WHERE status = <前置狀態>`；`COMMITTED` 後遲到釋放忽略，`RELEASED` 後遲到付款確認拒絕並交由 `ordering`／`payment` 退款補償 | P2：多賣家部分取消與部分回補 |
| `INV-FR-005` | 不可竄改的庫存異動流水帳（Inventory Ledger） | 每次庫存變動於**同一資料庫交易內**寫入 Append-only 異動明細；以 PostgreSQL `BEFORE UPDATE OR DELETE OR TRUNCATE` Trigger 禁止刪改清空（上線前可疊加 DB Role `REVOKE`） | P2：時間分區表 `DETACH` 歸檔 |
| `INV-FR-006` | 後台人工庫存調整（Delta 制） | 限 `OPS_ADMIN`／`SUPER_ADMIN`；僅支援相對增減量（Delta），禁止絕對值覆寫；扣減致 `available_qty < 0` 回 `409`；強制 `Idempotency-Key`（同 Key 同參數回第一次結果、不同參數回 `409`）與必填 `reason`（trim 後 5–500 Unicode 字元），寫入流水帳與審計日誌 | P2：`SELLER_OWNER`／`SELLER_STAFF`／`WAREHOUSE` 僅可調整自身 `seller_id` SKU |
| `INV-FR-007` | SKU 停售或商品下架時的既有預留保護 | 停售 SKU（`INACTIVE`）或下架商品不阻擋操作；既有進行中預留仍可於 15 分鐘內完成付款扣減（付款後正常履約，除非協調取消退款）或逾時釋放；僅禁止建立新預留 | — |
| `INV-FR-008` | 多品項併發排序防死鎖與重複 SKU 拒絕 | 多 SKU 預留、扣減、釋放、回補一律依 `sku_id` **昇冪排序**後依序加鎖／更新；同一筆請求出現重複 `sku_id` 直接回 `400` 拒絕 | — |
| `INV-FR-009` | 冪等鍵與數值邊界硬上限 | 預留／扣減／釋放／回補以 `checkout_id` 冪等（重送同動作回既有結果，品項或數量不符回 `409`）；單筆預留每 SKU `1`～`99` 件（不符回 `400`）；單次調帳 `delta != 0` 且 `\|delta\| <= 100,000`（不符回 `400`）；單 SKU 總庫存 `available_qty + reserved_qty <= 10,000,000`（超過回 `409`，絕不溢位回 `500`） | — |

#### 非功能需求（Non-Functional Requirements）

| 需求編號 | 類別 | 核心目標 |
| :--- | :--- | :--- |
| `INV-NFR-001` | 模組邊界與隔離 | `mercato_inventory` Schema 嚴格隔離，禁止跨 Schema JOIN／外鍵，僅透過 `inventory.api` 與非同步事件對外協作 |
| `INV-NFR-002` | 併發正確性與零超賣 | PostgreSQL 條件式原子更新＋依 `sku_id` 昇冪排序防死鎖＋短交易與鎖逾時防護，零超賣、零 AB-BA 死鎖 |
| `INV-NFR-003` | 帳本不可否認性與資料完整性 | DB Trigger 禁止修改／刪除／清空流水帳；DB CHECK 強制 `available_qty >= 0`、`reserved_qty >= 0`、`available_qty + reserved_qty <= 10,000,000` |
| `INV-NFR-004` | 錯誤語意一致 | 全面採用 RFC 9457 `application/problem+json`，附帶 `code` 與 `correlationId`，沿用全站錯誤碼規範 |
| `INV-NFR-005` | 可觀測性與告警試跑基準 | 對接 Grafana LGTM：單次人工調帳 `\|delta\| >= 1,000` 或 5 分鐘超過 20 次試跑告警基準、預留逾時釋放積壓告警；安全庫存低庫存自動補貨提醒排 P1／P2 |

### 1.3 名稱對照與設計差異（SA／SD 補註）

需求範圍與數值不變。以下補充本文用語與資料庫、程式的對應，以及兩處實作方式與本文字面不同的地方。設計見 [`docs/design/inventory.md`](../design/inventory.md)。

| 本文用語 | 資料庫、程式與事件使用的名稱 |
| :--- | :--- |
| 預留狀態 `RESERVED` | `HELD` |
| 預留狀態 `RESTOCKED` | `CANCELLED_RESTOCKED` |
| 流水類型 `MANUAL_ADJUST` | `ADJUST` |
| 流水類型 `RESTOCK` | `CANCEL_RESTOCK` |

`COMMITTED`、`RELEASED` 與流水類型 `RESERVE`、`COMMIT`、`RELEASE` 兩邊相同。另有流水類型 `REACQUIRE`，用於寬限期內重新扣回庫存。

- **差異一：回補可從任何狀態進入終態（`INV-FR-004`）。** 本文寫回補必帶 `WHERE status = 'COMMITTED'`。付款確認與取消是兩個非同步事件，取消可能先到；若此時略過，之後到達的付款確認會把庫存扣走，這批庫存就不會再回補。因此依 [`ADR-0005`](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md)，取消回補可從任何狀態轉為 `CANCELLED_RESTOCKED`：`HELD` 退回預留、`COMMITTED` 加回可售、`RELEASED` 只改狀態。先到的釋放或取消會留下空紀錄，擋住之後才到的預留。付款後的 30 分鐘寬限期內，可用 `reacquire` 從 `RELEASED` 重新扣回庫存。每個轉換仍以明確的前置狀態做條件更新，且只生效一次。
- **差異二：逾時由 `ordering` 判定（`INV-FR-003`、`INV-FR-004`）。** 15 分鐘到期時，由 `ordering` 以付款期限 `payment_deadline_at` 決定付款或逾時哪一方成立，再通知 `inventory` 釋放；`inventory` 不自行計時釋放。若兩邊各自計時，已付款但通知較晚到達的預留會被誤放，造成超賣。`inventory` 只保存期限，用來監控逾期未釋放的積壓，以及找出沒有訂單的孤兒預留（超過 45 分鐘，且先向 `ordering` 查證）。

---

## 二、角色與權限對接（接軌模組一 IAM）

本模組完全對接 [`docs/iam/prd-srs.md`](../iam/prd-srs.md) 的雙 Realm 隔離與資料驅動 RBAC（以權限點把關，不在業務邏輯寫死角色名稱）：

| 角色 | 所屬 Realm / 授權範圍 | 階段狀態 | 本模組操作權限與邊界 |
| :--- | :--- | :--- | :--- |
| **訪客（`GUEST`）／買家（`BUYER`）** | 匿名／`mercato-buyer` | **P0 啟用** | 僅可透過既有公開端點 `GET /api/v1/inventory/availability` 查詢商品規格之公開有貨狀態（已於模組二 H1 實作）；無法存取後台庫存明細、流水帳或發起任何庫存異動 |
| **平台營運（`OPS_ADMIN`）／超級管理員（`SUPER_ADMIN`）** | `mercato-staff`（強制 MFA）<br/>`scope_type = PLATFORM` | **P0 啟用**（P0 雙管理角色） | 透過權限點執行後台人工庫存調整（Delta 制，強制 `Idempotency-Key` 與 `reason`）、查詢各 SKU 庫存狀態（`available_qty`／`reserved_qty`）與異動流水帳 |
| **系統服務（`SYSTEM`）／內部模組呼叫（`ordering`）** | 內部模組介面（`inventory.api`）／事件消費／排程 | **P0 啟用** | `ordering` 透過內部介面與 Outbox／Inbox 事件觸發預留（Reserve）、確認扣減（Commit）、逾時／未付款釋放（Release）、已付款後取消回補（Restock）；系統排程執行逾時釋放與孤兒預留對帳掃描 |
| **賣家擁有者（`SELLER_OWNER`）／營運人員（`SELLER_STAFF`）／倉儲人員（`WAREHOUSE`）** | `mercato-buyer`<br/>`scope_type = SELLER`（`scope_id = seller_id`） | **P2 預留** | 僅能查詢與管理歸屬自身 `seller_id` 底下的 SKU 庫存與異動流水帳，嚴禁跨賣家查詢或調帳（越權存取依 IAM 隔離規範回傳 `404` 或 `403`） |

---

## 三、功能需求（FR）與業務規則（A + B + C 節定案）

### `INV-FR-001`：庫存帳本結構與單倉模型（P0 實作；多倉留 P2）

- **需求描述**：建立簡潔且具強一致性約束的 SKU 庫存帳本結構，清楚區分可售與預留數量，確保總在庫數可稽核且絕不為負。
- **業務規則**：
  1. **雙數量欄位**：每個 SKU 維護兩個核心數量欄位：
     - `available_qty`：目前可供新結帳預留之**可售庫存**。
     - `reserved_qty`：已由進行中結帳鎖定、等待付款確認之**已預留庫存**。
  2. **非負與總量定義**：`available_qty >= 0` 且 `reserved_qty >= 0`，兩者皆不可為負數；該 SKU 當前**總在庫量 = `available_qty + reserved_qty`**。
  3. **P0 單倉模型**：P0 階段每個 SKU 僅對應一筆庫存列，資料表不引入 `warehouse_id` 維度；多倉與多賣家分倉履約（含跨倉拆單與庫存調撥）留待 **P2** 擴充。

### `INV-FR-002`：新 SKU 初始庫存（P0 實作）

- **需求描述**：規範新商品規格建立時的庫存初始值，避免未完成實際進貨盤點的商品即遭買家下單。
- **業務規則**：
  1. **預設零庫存**：當模組二（`catalog`）新建 SKU 時，該 SKU 於庫存系統預設初始化為 **`available_qty = 0, reserved_qty = 0`**（預設缺貨狀態）。
  2. **入庫後始可售**：新 SKU 必須由具權限之營運人員（`OPS_ADMIN` 或 `SUPER_ADMIN`）透過後台人工庫存調整（`INV-FR-006`）執行正向入庫（`delta > 0`）後，方可供買家結帳預留。

### `INV-FR-003`：預留時機、TTL 與全有或全無（All-or-Nothing）（P0 實作）

- **需求描述**：明確定義庫存預留的觸發時機、有效期限與多品項缺貨處理方式，兼顧防止惡意佔庫存與結帳體驗。
- **業務規則**：
  1. **加購物車不預留**：買家將商品加入購物車時**不預留庫存**，避免未結帳購物車長期佔用可售量。
  2. **結帳綁定 `checkout_id` 預留**：買家按下結帳建立訂單時，前端先攜帶 `Idempotency-Key` 請求 `ordering`，由 `ordering` 唯一綁定並產生 `checkout_id` 後，再呼叫 `inventory` 針對該 `checkout_id` 執行預留。
  3. **預留效期（TTL）預設 15 分鐘**：每筆成功預留的預設有效期限為 **15 分鐘**（與訂單付款期限對齊）；超過 15 分鐘仍未完成付款確認者，由逾時機制自動觸發釋放（Release）並將數量回補至 `available_qty`。
  4. **多品項全有或全無（All-or-Nothing）與完整缺貨清單**：
     - 單筆結帳包含多個 SKU 時，只要其中**任一 SKU 可售庫存不足**，整筆交易必須完全回滾、**不保留任何部分預留**、所有相關 SKU 庫存維持原狀。
     - 缺貨拒絕回應必須**一次完整回報該筆結帳中所有缺貨的 SKU 清單**（承襲擱置 PR #19 精神，例如列出全部不足項目的 `skuId` 與需求／可售資訊），而非僅回報第一個缺貨項目，讓前端一次提示買家調整購物車。

### `INV-FR-004`：預留狀態機與前置狀態條件更新仲裁（對齊 ADR-0005）（P0 實作）

- **需求描述**：以嚴格前置狀態條件更新（CAS）約束每筆預留的生命週期，徹底消除付款確認、逾時釋放與訂單取消併發交錯時之雙重扣減或重複回補漏洞。
- **業務規則**：
  1. **預留識別與狀態流轉**：每筆預留紀錄以 `checkout_id` 唯一識別，核心狀態與庫存變動如下：
     - 建立預留成功 → 進入 **`RESERVED`**（`available_qty -= n`, `reserved_qty += n`）。
     - 付款確認扣減（Commit）：**`RESERVED` → `COMMITTED`**（`reserved_qty -= n`）。
     - 未付款逾時／取消釋放（Release）：**`RESERVED` → `RELEASED`**（`reserved_qty -= n`, `available_qty += n`）。
     - 已付款後取消回補（Restock）：**`COMMITTED` → `RESTOCKED`**（`available_qty += n`）。
  2. **嚴格前置狀態條件更新（CAS）**：
     - 所有預留狀態轉換 SQL **必須**以 `WHERE checkout_id = :checkoutId AND status = <前置狀態>` 執行：
       - Commit 與 Release 必帶 `WHERE status = 'RESERVED'`。
       - Restock 必帶 `WHERE status = 'COMMITTED'`。
     - 僅當受影響列數為 `1` 時才執行對應的庫存加減與流水帳寫入；受影響列數為 `0` 即代表狀態已由另一併發路徑勝出或已處理完畢，**絕不重複加減庫存**。
  3. **併發仲裁原則**：
     - **付款確認撞上逾時釋放**：兩者同毫秒併發競爭 `WHERE status = 'RESERVED'` 時，PostgreSQL 行級鎖保證僅有一方勝出。
     - **已 `COMMITTED` 後收到遲到 Release**：直接忽略（No-Op），不可把已付款商品的庫存釋放回可售池。
     - **已 `RELEASED` 後收到遲到 Commit**：拒絕扣減庫存並回報仲裁拒絕結果，交由 `ordering`／`payment` 啟動退款補償流程（或依 [`ADR-0005`](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md) 之寬限期顯式恢復機制處理，具體銜接由 SA/SD 收斂）。

### `INV-FR-005`：不可竄改的庫存異動流水帳（Inventory Ledger）（P0 實作；分區歸檔留 P2）

- **需求描述**：建立完整且不可否認的庫存變動帳本，確保每一件商品的增減皆有跡可循，支援帳務核對與異常稽核。
- **業務規則**：
  1. **同交易原子寫入**：每一次庫存變動——包含**後台人工調帳、結帳預留（Reserve）、付款確認扣減（Commit）、逾時／未付款釋放（Release）、已付款取消回補（Restock）**——必須在**同一個資料庫交易內**寫入一筆 Append-only 異動明細。
  2. **必備明細欄位**：每筆流水紀錄須包含：
     - 異動類型（例如 `MANUAL_ADJUST`、`RESERVE`、`COMMIT`、`RELEASE`、`RESTOCK`）
     - 目標 `sku_id`、增減量（`available_delta`、`reserved_delta`）
     - 異動前後快照（`available_before`、`available_after`、`reserved_before`、`reserved_after`）
     - 關聯單號（`checkout_id` 或人工調整單號）
     - 操作者（`actor_id`／`SYSTEM`）、操作原因（`reason`，人工調帳必填）與 UTC 時間戳。
  3. **資料庫層防刪改（Trigger＋權限縱深防禦）**：
     - 必須於流水帳資料表建立 PostgreSQL **`BEFORE UPDATE OR DELETE OR TRUNCATE`** Trigger，直接拋出例外強制禁止任何修改、刪除或清空操作。
     - 正式環境上線前可進一步於資料庫 Role 層級疊加 `REVOKE UPDATE, DELETE, TRUNCATE` 權限，形成雙重防護。
  4. **P2 歸檔預留**：未來隨著交易量成長，流水帳資料表可導入依時間範圍（Range Partitioning）之分區表，並透過 `DETACH PARTITION` 進行冷資料歸檔，無須執行 `DELETE`。

### `INV-FR-006`：後台人工庫存調整（Delta 制）（P0 實作；賣家自助調帳留 P2）

- **需求描述**：提供營運人員安全、冪等且具完整稽核軌跡的庫存盤點與進出貨調整介面，防止併發覆寫造成庫存帳目失準。
- **業務規則**：
  1. **權限控管**：P0 僅限 **`OPS_ADMIN`** 與 **`SUPER_ADMIN`** 透過 RBAC 權限點執行；一般買家、訪客與未授權帳號一律拒絕（`401`／`403`）。
  2. **僅支援相對增減量（Delta 制）**：
     - 調帳 API 僅接受相對增減量 `delta`（例如進貨 `+50`、盤虧 `-3`），**嚴禁提供直接覆寫為絕對庫存值的端點或模式**，避免營運盤點送出瞬間恰有買家下單而覆蓋交易扣減結果。
     - 執行負向調帳時，以條件式原子更新檢核扣減後不得使 `available_qty < 0`；若不足以扣減，直接回傳 **`409`** 拒絕，不進行部分扣減。
  3. **強制冪等（`Idempotency-Key`）**：
     - 每次人工調帳請求**必須**攜帶 `Idempotency-Key`（缺漏或格式不合法回傳 `400`）。
     - 相同 `Idempotency-Key` 且請求參數完全一致之重送，直接回傳第一次執行的成功結果，**絕不重複加減庫存**。
     - 相同 `Idempotency-Key` 但請求參數（如 `skuId`、`delta`、`reason`）不同者，一律回傳 **`409`** 衝突拒絕。
  4. **必填操作原因與雙重留痕**：
     - 每次人工調帳**必填操作原因（`reason`）**，驗證規則對齊模組一與模組二：先去除前後空白（trim），長度須介於 **5 至 500 Unicode 字元（含）**；未提供、全空白、少於 5 字元或超過 500 字元一律回傳 **`400`**，**嚴禁靜默截斷**。
     - 調帳成功須於同一交易寫入庫存異動流水帳（`INV-FR-005`）與後台管理審計日誌（含 `actor`、時間、`delta`、前後數量、`reason`、`correlationId`）。

### `INV-FR-007`：SKU 停售或商品下架時的既有預留保護（P0 實作）

- **需求描述**：釐清商品目錄下架／停售與庫存既有預留之跨模組行為，避免下架作業卡死或誤殺正在付款中的買家訂單。
- **業務規則**：
  1. **不阻擋下架／停售**：營運於模組二將 SKU 設為 `INACTIVE` 或將商品（SPU）下架（`INACTIVE`）／封存（`ARCHIVED`）時，**不因該 SKU 仍有進行中預留而阻擋下架操作**。
  2. **既有預留正常走完生命週期**：已建立的進行中預留（`RESERVED`）不受下架影響，仍可於原 **15 分鐘**效期內完成付款確認扣減（`COMMITTED`），或於逾時後自動釋放（`RELEASED`）。
  3. **已付款正常履約**：一旦既有預留完成付款確認，該筆訂單應**正常履約出貨**；若確實無法出貨，須由賣家／營運與買家協調後走正式訂單取消與退款流程（進而觸發 `RESTOCKED`）。
  4. **禁止新預留**：SKU 停售或商品下架後，僅禁止針對該 SKU 建立**新的結帳預留**（由 `ordering` 結帳前即時回源檢核 `catalog` 商品與 SKU 狀態）。

### `INV-FR-008`：多品項併發排序防死鎖與重複 SKU 拒絕（P0 實作）

- **需求描述**：以確定性加鎖順序從演算法層消除資料庫死鎖，並以嚴格輸入檢查避免重複明細引發誤扣或歧義。
- **業務規則**：
  1. **依 `sku_id` 昇冪排序加鎖**：所有涵蓋多個 SKU 的庫存寫入操作（預留、確認扣減、釋放、取消回補），應用層在執行任何資料庫列更新或加鎖前，必須統一先依 **`sku_id` 昇冪排序**（採用不受資料庫 collation 影響之穩定字典序），確保所有併發交易以完全一致的順序取得行鎖，根除 AB-BA 交叉死鎖。
  2. **拒絕重複 `sku_id`**：單筆請求的明細清單中若出現重複的 `sku_id`，直接回傳 **`400`** 拒絕，要求呼叫端先行合併數量後再送出，**禁止後端靜默合併或只取其中一筆**。

### `INV-FR-009`：冪等鍵與數值邊界硬上限（P0 實作）

- **需求描述**：明確訂定所有交易型庫存操作之冪等鍵規則與各項數值硬上限，防堵重複請求、人為手滑輸入與資料庫整數溢位異常。
- **業務規則**：
  1. **交易操作以 `checkout_id` 為冪等鍵**：
     - 預留（Reserve）、確認扣減（Commit）、釋放（Release）與取消回補（Restock）一律以 `checkout_id` 作為冪等識別鍵。
     - 相同 `checkout_id` 重送相同動作時，回傳既有結果且不重複加減庫存；若重送預留請求時所帶之 SKU 品項或數量與既有預留紀錄不符，回傳 **`409`** 拒絕。
  2. **單筆預留每 SKU 數量上限**：每個 SKU 單筆預留數量須為正整數 **`1` ～ `99`**；小於 1、大於 99 或非整數一律回傳 **`400`**。
  3. **單次人工調帳 `delta` 邊界**：
     - `delta` 不可為 `0`。
     - 單次調帳絕對值硬上限為 **`100,000` 件**（即 `-100,000 <= delta <= 100,000` 且 `delta != 0`）；超過上限或為 `0` 一律回傳 **`400`**，防止營運人員誤觸鍵盤造成帳目巨幅偏差。
  4. **單一 SKU 總庫存硬上限**：
     - 任一 SKU 之總在庫量（`available_qty + reserved_qty`）硬上限為 **`10,000,000` 件**（一千萬件）。
     - 若人工調帳（或其他入庫異動）將使 `available_qty + reserved_qty > 10,000,000`，須於業務與資料庫層拒絕並回傳 **`409`**，**絕不可發生整數溢位而回傳 `500`**。

---

## 四、非功能需求（NFR）

### `INV-NFR-001`：模組邊界與隔離

1. **Schema-per-Module 硬隔離**：`inventory` 獨佔 PostgreSQL Schema `mercato_inventory`；嚴禁跨 Schema 建立外鍵、視圖（View）或執行跨 Schema `JOIN`（例如直接 `JOIN mercato_catalog.sku` 或 `mercato_ordering.orders`）。
2. **公開介面與事件協作**：其他模組（如 `ordering`、`catalog`）僅可透過 `inventory.api` 公開介面、既有公開查詢 API（`GET /api/v1/inventory/availability`）或核定之事件契約與 `inventory` 互動。
3. **CI 自動守門**：所有跨模組依賴規則由 `arch-tests/`（ArchUnit＋Spring Modulith）於 CI 強制把關，違規即阻斷建置。

### `INV-NFR-002`：併發正確性與零超賣

1. **零超賣條件更新**：所有扣減可售庫存的寫入必須採 PostgreSQL 單語句條件式原子更新（`WHERE available_qty >= :qty` 或 `available_qty + :delta >= 0`），不採應用層先讀後寫，亦不將 Redis 作為庫存真相（對齊 [`ADR-0003`](../adr/ADR-0003-postgresql-conditional-update-for-inventory.md)）。
2. **零死鎖與短交易約束**：多品項操作強制依 `sku_id` 昇冪排序加鎖；庫存資料庫交易內**嚴禁執行任何外部 HTTP／RPC 呼叫或耗時操作**，並配置合理交易鎖逾時（Lock Timeout）與查詢逾時，避免單一熱點 SKU 拖垮資料庫連線池。
3. **高併發驗證目標**：延續 `p0a-test-plan.md` 基準，1,000 併發搶購最後 1 件 SKU 時須恰好 1 筆成功、999 筆缺貨（`409`），零超賣、零 `5xx`。

### `INV-NFR-003`：帳本不可否認性與資料完整性

1. **流水帳防刪改**：庫存異動流水帳表必須啟用 PostgreSQL `BEFORE UPDATE OR DELETE OR TRUNCATE` Trigger 阻擋一切改寫與清空行為；正式環境上線前可再疊加 DB Role `REVOKE UPDATE, DELETE, TRUNCATE`。
2. **資料庫層硬約束**：庫存主表必須具備資料庫 `CHECK` 約束：`available_qty >= 0`、`reserved_qty >= 0`、`available_qty + reserved_qty <= 10,000,000`，確保即使發生程式錯誤也無法破壞不變量。
3. **帳實相符可稽核**：任一 SKU 的流水帳異動加總必須可與庫存主表當前 `available_qty`、`reserved_qty` 完全核對一致。

### `INV-NFR-004`：錯誤語意一致

所有 `inventory` HTTP API 錯誤回應一律遵循 RFC 9457 `application/problem+json`，附帶業務錯誤碼 `code` 與追蹤識別碼 `correlationId`，並沿用全站既有錯誤語意（具體新增業務錯誤碼清單由 SA/SD 統一註冊）：
- 請求格式錯誤、重複 `sku_id`、預留數量不在 `1`～`99`、`delta == 0` 或 `|delta| > 100,000`、缺少 `Idempotency-Key`、`reason` 不符 trim 後 5–500 Unicode 字元：`400 INVALID_REQUEST`
- 未登入或 Token 無效：`401 UNAUTHENTICATED`
- 權限點不足或跨 Realm 存取：`403 FORBIDDEN`（帳號停權／停用為 `403 ACCOUNT_NOT_ACTIVE`）
- 目標 SKU 或查詢資源不存在：`404 NOT_FOUND`
- 業務狀態與數量衝突（缺貨含完整缺貨 SKU 清單、扣減致 `available_qty < 0`、總庫存超過 `10,000,000`、`Idempotency-Key` 同 Key 不同參數、`checkout_id` 品項／數量不符、預留狀態仲裁拒絕）：`409` 對應業務錯誤碼
- 超過 API 限流配額：`429 RATE_LIMITED`（明確區分於 `409` 缺貨，避免誤導買家與告警）

### `INV-NFR-005`：可觀測性與告警試跑基準（對接 DevOps）

所有關鍵指標與結構化日誌須接入 OpenTelemetry 與 Grafana LGTM（Prometheus／Mimir、Loki、Tempo），並以 `correlationId`、`traceparent`、`checkoutId`、`skuId`（限日誌／Trace，指標標籤遵守低基數規範）串聯追蹤：

| 告警類別 | 試跑基準／監控訊號 | 階段與維運說明 |
| :--- | :--- | :--- |
| **異常人工調帳告警（試跑基準）** | 單次人工調帳 **`\|delta\| >= 1,000`**，或 **5 分鐘內人工調帳次數超過 20 次** | **P0 啟用（試跑基準）**：即時偵測營運誤輸入、批次腳本異常或管理帳號遭濫用；正式數值可由 DevOps 依上線後實際流量微調 |
| **預留逾時釋放積壓告警** | 超過 15 分鐘 TTL 仍停留在 `RESERVED` 之逾期未釋放筆數與最舊逾期秒數 | **P0 啟用**：偵測逾時排程停擺或 `ordering → inventory` 釋放指令積壓，防止庫存被假性鎖死 |
| **預留仲裁拒絕與事件失敗告警** | 遲到付款命中已 `RELEASED` 遭拒次數、Outbox／Inbox 指令轉 `FAILED` 次數 | **P0 啟用**：快速發現跨模組狀態落差與需人工對帳／退款補償之異常 |
| **安全庫存與低庫存自動補貨提醒** | `available_qty <= safety_stock_threshold` 觸發營運／賣家通知 | **P1／P2 預留**：本階段不建置安全庫存門檻與自動補貨提醒 |

---

## 五、UML 圖表（Mermaid）

### 5.1 Use Case 圖：角色與系統邊界

```mermaid
flowchart LR
    %% 外部與前台角色
    subgraph EXT["前台與賣家端角色"]
        GUEST_BUYER(["訪客 Guest / 買家 Buyer<br/>(P0 · 公開查詢)"])
        SELLER(["賣家擁有者 / 營運 / 倉儲<br/>SELLER_OWNER / SELLER_STAFF / WAREHOUSE<br/>(P2 預留 · scope: SELLER)"])
    end

    %% 平台管理角色
    subgraph INT["平台管理角色（mercato-staff）"]
        ADMIN(["平台營運 Ops Admin /<br/>超級管理員 Super Admin<br/>(P0 雙管理角色)"])
    end

    %% 內部模組與系統排程
    subgraph SYS["內部模組與系統排程"]
        ORDERING(["模組：ordering<br/>(P0 · 結帳 / 付款 / 取消呼叫)"])
        SCHEDULER(["System：逾時釋放與<br/>孤兒預留掃描排程<br/>(P0 · 15 分鐘 TTL)"])
    end

    %% 系統邊界
    subgraph BOUNDARY["模組三：庫存管理（inventory · mercato_inventory）"]
        UC_AVAIL(("查詢公開可售狀態<br/>GET /api/v1/inventory/availability<br/>[既有 H1]"))
        UC_ADJUST(("後台人工庫存調整 Delta 制<br/>(Idempotency-Key + reason + 流水帳)<br/>[INV-FR-006, 009]"))
        UC_QUERY(("查詢 SKU 庫存明細與<br/>不可竄改異動流水帳<br/>[INV-FR-001, 005]"))
        UC_RESERVE(("結帳預留 Reserve<br/>(All-or-Nothing + 昇冪排序)<br/>[INV-FR-003, 008, 009]"))
        UC_COMMIT(("付款確認扣減 Commit<br/>(CAS: status = RESERVED)<br/>[INV-FR-004]"))
        UC_RELEASE(("未付款逾時 / 取消釋放 Release<br/>(CAS: status = RESERVED)<br/>[INV-FR-003, 004]"))
        UC_RESTOCK(("已付款後取消回補 Restock<br/>(CAS: status = COMMITTED)<br/>[INV-FR-004]"))
        UC_SELLER_ADJ(("管理自有 seller_id SKU 庫存<br/>與分倉調帳<br/>[P2 預留]"))
    end

    %% 關聯連線
    GUEST_BUYER --> UC_AVAIL

    ADMIN --> UC_ADJUST
    ADMIN --> UC_QUERY

    ORDERING --> UC_RESERVE
    ORDERING --> UC_COMMIT
    ORDERING --> UC_RELEASE
    ORDERING --> UC_RESTOCK

    SCHEDULER --> UC_RELEASE

    SELLER -. "P2 啟用" .-> UC_SELLER_ADJ
    SELLER -. "P2 啟用" .-> UC_QUERY
```

### 5.2 State Diagram：預留紀錄（Reservation）狀態機與 CAS 仲裁

```mermaid
stateDiagram-v2
    [*] --> RESERVED : 結帳預留成功 [available -= n, reserved += n, TTL 15 分鐘, 寫入流水帳]

    RESERVED --> COMMITTED : 付款確認 Commit [CAS: status = RESERVED; reserved -= n, 寫入流水帳]

    RESERVED --> RELEASED : 未付款逾時或取消 Release [CAS: status = RESERVED; reserved -= n, available += n, 寫入流水帳]

    COMMITTED --> RESTOCKED : 已付款後取消回補 Restock [CAS: status = COMMITTED; available += n, 寫入流水帳]

    COMMITTED --> COMMITTED : 遲到的逾時釋放 Release [CAS 影響 0 列 -> 直接忽略 No-Op]

    RELEASED --> RELEASED : 遲到的付款確認 Commit [CAS 影響 0 列 -> 拒絕扣庫存，交由 ordering/payment 退款補償]

    RESTOCKED --> [*] : 終態（不可逆，重複指令皆略過）

    note right of RESERVED
        嚴格前置條件更新 [INV-FR-004]：
        付款確認與 15 分鐘逾時釋放若同毫秒併發，
        雙方皆以 WHERE status = RESERVED 競爭，
        PostgreSQL 行鎖保證僅有一方影響 1 列勝出，
        敗方影響 0 列，絕不重複加減庫存。
    end note
```

### 5.3 Activity Diagram：多品項結帳預留與付款／逾時併發仲裁流程

```mermaid
flowchart TD
    %% 第一段：多品項結帳預留（All-or-Nothing）
    START(["開始：買家點擊結帳<br/>(前端帶 Idempotency-Key 給 ordering 綁定 checkout_id)"]) --> VALIDATE{"輸入驗證 [INV-FR-008, 009]：<br/>1. 是否有重複 sku_id？<br/>2. 每 SKU 數量是否為 1–99？"}
    VALIDATE -- "不合法" --> ERR_400["回傳 400 INVALID_REQUEST<br/>(不靜默合併或修正)"]
    ERR_400 --> END_STOP(["結束"])

    VALIDATE -- "通過" --> IDEMP{"檢查 checkout_id 冪等鍵：<br/>是否已存在預留紀錄？"}
    IDEMP -- "已存在且明細相同" --> RET_EXIST["冪等回傳既有預留結果<br/>(不重複扣庫存)"]
    RET_EXIST --> END_STOP
    IDEMP -- "已存在但品項或數量不符" --> ERR_409_IDEMP["回傳 409 衝突拒絕"]
    ERR_409_IDEMP --> END_STOP

    IDEMP -- "首次預留" --> SORT["依 sku_id 昇冪排序所有明細<br/>(消除 AB-BA 死鎖) [INV-FR-008]"]
    SORT --> TX_RES["開啟本地資料庫交易（mercato_inventory）<br/>逐筆執行條件式原子更新：<br/>UPDATE stock SET available -= qty, reserved += qty<br/>WHERE sku_id = :id AND available_qty >= :qty"]
    TX_RES --> CHK_ALL{"是否全部 SKU<br/>皆更新成功？"}

    CHK_ALL -- "有任一 SKU 缺貨" --> COLLECT["彙整本筆結帳所有缺貨的 SKU 清單<br/>並 ROLLBACK 整筆交易<br/>(零部分預留，庫存不變) [INV-FR-003]"]
    COLLECT --> ERR_OOS["回傳 409 OUT_OF_STOCK<br/>(一次完整回報所有缺貨 SKU)"]
    ERR_OOS --> END_STOP

    CHK_ALL -- "全部成功" --> WRITE_RES["同交易寫入：<br/>1. reservation (status = RESERVED, TTL = 15m)<br/>2. Append-only 庫存流水帳 (RESERVE)"]
    WRITE_RES --> COMMIT_RES["提交交易：預留生效<br/>進入 15 分鐘等待付款期"]

    %% 第二段：付款確認 vs 15 分鐘逾時釋放 併發仲裁
    COMMIT_RES --> RACE{"併發事件到達：<br/>付款確認 (Commit) vs 15 分鐘逾時釋放 (Release)"}

    RACE -- "付款確認 Commit" --> CAS_COMMIT["執行條件更新：<br/>UPDATE reservation SET status = COMMITTED<br/>WHERE checkout_id = :id AND status = RESERVED"]
    CAS_COMMIT --> WIN_COMMIT{"影響列數 == 1？"}
    WIN_COMMIT -- "是（付款勝出）" --> APPLY_COMMIT["同交易扣減 reserved_qty -= n<br/>並寫入流水帳 (COMMIT)<br/>後續若買家取消可走 Restock (COMMITTED -> RESTOCKED)"]
    APPLY_COMMIT --> END_DONE(["結束"])
    WIN_COMMIT -- "否（已由 Release 搶先釋放）" --> REJECT_COMMIT["拒絕扣減庫存（不改庫存）<br/>回報仲裁拒絕，交由 ordering / payment 走退款補償"]
    REJECT_COMMIT --> END_DONE

    RACE -- "逾時 / 未付款釋放 Release" --> CAS_REL["執行條件更新：<br/>UPDATE reservation SET status = RELEASED<br/>WHERE checkout_id = :id AND status = RESERVED"]
    CAS_REL --> WIN_REL{"影響列數 == 1？"}
    WIN_REL -- "是（逾時釋放勝出）" --> APPLY_REL["同交易還原 reserved_qty -= n, available_qty += n<br/>並寫入流水帳 (RELEASE)"]
    APPLY_REL --> END_DONE
    WIN_REL -- "否（已 COMMITTED 或已 RELEASED）" --> IGNORE_REL["直接忽略（No-Op）<br/>絕不釋放已付款庫存或重複回補"]
    IGNORE_REL --> END_DONE
```

---

## 六、既有資產與擱置 PR 盤點表（供架構師 Henry 於 SA／SD 階段統一評估）

在展開模組三詳細設計前，請架構師 Henry 於 SA／SD 階段統一盤點並收斂下列既有程式碼、設計文件、ADR 與擱置 PR，避免新舊規格分叉：

| 資產／PR 編號 | 位置／主題 | 現況摘要 | 給 Henry（SA／SD）的盤點與收斂建議 |
| :--- | :--- | :--- | :--- |
| **既有模組程式碼** | `mercato-core/modules/inventory` | `main` 已有初版庫存預留、狀態機、Outbox／Inbox 事件消費與 H1 公開查詢（`GET /api/v1/inventory/availability`），已部分套用 `ADR-0012` jOOQ（產生碼與批次可售查詢已使用；其餘 SQL 仍為 `JdbcClient`，依 ADR-0012 不必改寫），尚缺後台 Delta 人工調帳 API、10M 總庫存上限、1–99 預留上限與流水帳 DB Trigger | 對照本 PRD `INV-FR-001` ～ `INV-FR-009` 盤點缺口，於 SA／SD 統一規劃補齊流水帳 Trigger、後台 Delta 調帳 API、`Idempotency-Key` 衝突檢核與數值硬上限；新查詢使用 jOOQ，既有 SQL 不必為此改寫 |
| **既有設計文件與 ADR** | [`docs/design/inventory.md`](../design/inventory.md)、[`ADR-0003`](../adr/ADR-0003-postgresql-conditional-update-for-inventory.md)、[`ADR-0005`](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md) | 既有文件採用 `HELD`／`CANCELLED_RESTOCKED` 狀態命名，並包含 `ReReserveAndCommit` 寬限期恢復、亂序吸收與空紀錄規則；未涵蓋後台人工調帳 API、`reason` 驗證、10M／100K／99 硬上限與流水帳防刪改 Trigger | 核對本 PRD 狀態命名（`RESERVED`／`COMMITTED`／`RELEASED`／`RESTOCKED`）與既有 `ADR-0005` 命名／寬限期規則之對應，決定統一命名或映射，並同步更新 `docs/design/inventory.md` 與相關 ADR |
| **擱置 PR #19** | 一次回報全部缺貨 SKU（`feat/inventory-all-shortages`） | 原實作方向為多品項預留缺貨時一次回報所有缺貨 SKU，而非僅回第一個 | 需求方向已正式納入本 PRD `INV-FR-003`；請 Henry 評估於模組三新實作整合該設計後關閉 PR #19 或沿用其核心邏輯 |
| **擱置 PR #22** | `ADR-0004`／`ADR-0005` 修正 | 針對 Outbox／Inbox 與庫存狀態機 ADR 之修訂稿，先前擱置待模組三統整 | 請 Henry 逐條核對有效條文，將仍適用之修訂併入模組三 SA／SD 與 ADR 收尾後處置該 PR |
| **擱置 PR #23** | 購物車（`feat/p0a-cart`） | 屬於模組四（`cart`）範疇 | **維持擱置不動**，待模組四啟動時再行盤點 |

---

## 七、驗收標準與交棒清單

### 7.1 功能驗收標準（對應 `INV-FR-001` ～ `INV-FR-009`）

| 需求編號 | 驗收標準（Acceptance Criteria） |
| :--- | :--- |
| `INV-FR-001` | 1. 每個 SKU 僅維護一筆單倉庫存列（不含 `warehouse_id`），包含 `available_qty` 與 `reserved_qty`，資料庫硬約束保證兩者皆 `>= 0`。<br/>2. 任何正常交易或調帳後，總在庫量恆等於 `available_qty + reserved_qty`。 |
| `INV-FR-002` | 1. 模組二新建 SKU 後，該 SKU 庫存預設為 `available_qty = 0, reserved_qty = 0`（公開查詢顯示無貨、結帳預留回 `409`）。<br/>2. 營運人員透過後台人工調帳入庫正向數量後，該 SKU 方可成功被預留。 |
| `INV-FR-003` | 1. 加入購物車不改變 `available_qty` 與 `reserved_qty`；結帳時以 `ordering` 產生之 `checkout_id` 預留成功，預留預設效期為 15 分鐘，逾時未付款自動釋放回補。<br/>2. 多品項結帳中若有 2 個以上 SKU 缺貨，整筆預留完全回滾、所有 SKU 庫存維持原狀，且回應**一次完整列出全部缺貨的 SKU 清單**。 |
| `INV-FR-004` | 1. `RESERVED → COMMITTED`（`reserved -= n`）、`RESERVED → RELEASED`（`reserved -= n, available += n`）、`COMMITTED → RESTOCKED`（`available += n`）皆嚴格透過 `WHERE status = <前置狀態>` 執行。<br/>2. 付款確認與逾時釋放同毫秒併發時，僅有一方勝出；已 `COMMITTED` 後遲到釋放直接忽略（庫存不變）；已 `RELEASED` 後遲到付款確認拒絕扣庫存，交由 `ordering`／`payment` 走退款補償。 |
| `INV-FR-005` | 1. 人工調帳、預留、確認扣減、逾時釋放、取消回補每次變動皆於同一交易寫入一筆完整流水帳紀錄（含前後數量、異動量、關聯單號、操作者、原因、時間）。<br/>2. 對流水帳表執行 `UPDATE`、`DELETE` 或 `TRUNCATE` 皆遭 PostgreSQL Trigger 強制拒絕。 |
| `INV-FR-006` | 1. 僅 `OPS_ADMIN` 與 `SUPER_ADMIN` 可呼叫後台人工調帳 API；其他角色或未登入回 `401`／`403`。<br/>2. 僅支援 Delta 相對增減，不提供絕對值覆寫；負向調帳致 `available_qty < 0` 回 `409` 拒絕。<br/>3. 強制帶 `Idempotency-Key`：同 Key 同參數重送回傳第一次結果且不重複加減；同 Key 不同參數回 `409`。<br/>4. 必填 `reason`：未提供、全空白、trim 後 4 字元或 501 字元皆回 `400`（嚴禁靜默截斷）；5 字元與 500 字元通過並完整寫入流水帳與審計日誌。 |
| `INV-FR-007` | 1. SKU 尚有進行中 `RESERVED` 預留時，營運將 SKU 設為 `INACTIVE` 或下架商品仍可成功不被阻擋。<br/>2. 既有預留於 15 分鐘內完成付款仍可正常 `COMMITTED` 並履約（或逾時 `RELEASED`），但針對已停售 SKU 無法建立新的預留。 |
| `INV-FR-008` | 1. 兩筆併發結帳以相反順序（如 `[SKU-A, SKU-B]` 與 `[SKU-B, SKU-A]`）請求預留、扣減或釋放時，因強制依 `sku_id` 昇冪排序加鎖而零死鎖通過。<br/>2. 單筆請求包含重複 `sku_id` 時直接回傳 `400`，不靜默合併。 |
| `INV-FR-009` | 1. 同 `checkout_id` 重送相同預留／扣減／釋放／回補回傳既有結果、不重複加減；重送預留但品項或數量不符回 `409`。<br/>2. 單筆預留某 SKU 數量為 `0`、`-1` 或 `100` 回 `400`；`1` 與 `99` 可通過。<br/>3. 單次人工調帳 `delta = 0`、`100,001` 或 `-100,001` 回 `400`；`±100,000` 可通過。<br/>4. 調帳後 `available_qty + reserved_qty > 10,000,000` 回 `409` 拒絕，絕不整數溢位回 `500`。 |

> **補充 NFR 驗收點**：ArchUnit／Spring Modulith 確認無跨 Schema 存取；1,000 併發搶購最後 1 件零超賣且零 `5xx`；全部錯誤符合 RFC 9457 `application/problem+json`；單次人工調帳 `|delta| >= 1,000` 或 5 分鐘 > 20 次與預留逾時積壓可接入 Grafana 告警規則。

### 7.2 跨團隊交棒清單（遵循省額度與 4:3:3 分池錯開原則）

為避免在架構定稿前多角色並行造成重工，並遵循省額度與 4:3:3 資源分池原則，本模組採**三階段錯開交棒**：

| 執行順序 | 承接人／角色 | 交付目標 | 對應重點 |
| :---: | :--- | :--- | :--- |
| **Step 1（先行）** | **Henry**（SA / SD） | 模組三 SA／SD、UML 細化與既有資產／PR #19／PR #22 盤點收斂 | 1. 依據本 PRD 與第六節盤點表，統一收斂既有 `modules/inventory`、`docs/design/inventory.md`、`ADR-0003`、`ADR-0005`（含狀態命名與寬限期銜接）及擱置 PR #19、PR #22 之處置決議（維持 PR #23 擱置）。<br/>2. 產出完整 ERD（含流水帳 Trigger 與 `available + reserved <= 10,000,000` 約束）、Sequence Diagrams（全有或全無預留、付款／逾時 CAS 仲裁、後台 Delta 調帳冪等）、專屬 `409` 錯誤碼清單與 jOOQ 套用規劃。 |
| **Step 2（待 SA／SD 定稿後）** | **後端團隊**（Backend） | OpenAPI Spec 與 Flyway DB Schema（及後續程式實作） | 依據定稿 SA／SD 產出後台人工調帳與庫存／流水帳查詢 OpenAPI 契約、`mercato_inventory` Flyway migrations（含 Append-only Trigger 與硬上限 CHECK）、RBAC 權限點與 jOOQ 資料存取實作。 |
| **Step 2（待 SA／SD 定稿後）** | **Alex**（UI / UX） | 後台庫存管理與流水帳 UI Spec | 依據定稿 SA／SD 設計後台庫存列表、Delta 人工調帳表單（防手滑提示、必填 `reason` 字數提示、`Idempotency-Key` 保護與 `409` 錯誤呈現）及不可竄改流水帳查詢介面規格。 |
| **Step 3（待 Step 2 契約就緒後）** | **Dennis**（DevOps / SRE） | 維運告警基線與 Grafana 規則 | 建立人工調帳異常試跑基準告警（`\|delta\| >= 1,000` 或 5 分鐘 > 20 次）、預留逾時釋放積壓告警、指令拒絕／Outbox 失敗告警與既有儀表板整合。 |
| **Step 3（待 Step 2 契約就緒後）** | **Mary**（QA） | QA 測試計畫與 RTM（需求追蹤矩陣） | 以 `INV-FR-001` ～ `INV-FR-009` 與 `INV-NFR-001` ～ `INV-NFR-005` 建立 RTM，覆蓋 1,000 併發防超賣、全有或全無完整缺貨清單、相反順序防死鎖、付款撞逾時 CAS 仲裁、流水帳 Trigger 防刪改、Delta 調帳冪等與 99／100K／10M 邊界測試。 |
