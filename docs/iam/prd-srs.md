# 模組一：會員與權限（IAM）PRD & SRS

> **文件用途**：作為 `mercato` 模組一「會員與權限（IAM）」的產品需求（PRD）與軟體需求規格（SRS）單一事實來源，供架構設計（SA/SD）、介面規格（UI）、後端實作（API/DB）、測試追蹤矩陣（RTM）與維運告警基線直接參照。
> **依據文件**：[`mercato.md`](../mercato.md) v1.5.1、[`ADR-0001`](../adr/ADR-0001-naming-schema-per-module-and-boundary-enforcement.md)
> **所屬模組**：`iam`（PostgreSQL Schema：`mercato_iam`；Keycloak Realms：`mercato-buyer`、`mercato-staff`）
> **版本與狀態**：v1.1（2026-12-29）— A / B / C 節需求定案，並同步業主決策（D1–D21）與 QA 規格釐清（PR #25）
> **關聯設計與維運文件**：`docs/design/iam.md`、`docs/iam/ui-spec.md`、`docs/iam/operations-baseline.md`
> **需求編號空間**：功能需求 `IAM-FR-001` ～ `IAM-FR-009`、非功能需求 `IAM-NFR-001` ～ `IAM-NFR-005`

---

## 一、文件資訊與需求編號總覽

### 1.1 專案階段與實作邊界

本規格依 `mercato` 階段路線圖明確區分 **P0 實作範圍** 與 **P1 / P2 預留規格**。P0 階段須將資料模型與安全邊界一次到位，使 P1 / P2 擴充時無須修改既有核心 Schema 或重構授權架構。

| 階段 | 定位 | 本模組（IAM）涵蓋範圍 |
| :--- | :--- | :--- |
| **P0（本階段實作）** | 核心交易與安全基線 | 雙 Realm 隔離（`mercato-buyer`、`mercato-staff`）、資料驅動 RBAC、訪客邊界、買家「先驗 Email 再設密」註冊流程、暴力破解鎖定與入口 IP 限流、內部強制 MFA（遺失走維運 Runbook）、密碼異動／裝置登出撤銷、內部開帳與防呆、帳號停權／停用 0 秒即時生效、不可竄改安全審計日誌。<br/>**UI 實作邊界**：`docs/iam/ui-spec.md` 先行完整定稿所有畫面規格；**P0 實作採 Keycloak 託管登入／帳號管理頁面搭配後端 IAM API**，客製化 SPA 畫面留至 P1（與 `docs/mercato.md` 一致） |
| **P1（規格預留、P1 實作）** | 買家體驗與法遵完善 | 客製化前後台 SPA 畫面（Nuxt 買家前台／React 管理後台，含買家自助 MFA 管理）、匿名訪客購物車與登入後合併、買家主動註銷帳號（`IAM-FR-008`，P0 定規格、P1 實作）、買家第三方 OAuth 登入（如 Google / Apple） |
| **P2（架構預留、P2 啟用）** | 多賣家平台化與高安全治理 | 第三方賣家帳號（`Seller Owner`、`Seller Staff`）啟用、`SELLER` 店鋪範圍授權落地、平台細分角色（客服、財務／稽核、倉儲／物流）啟用、手機簡訊驗證（SMS OTP）、高風險操作雙人覆核（Maker-Checker）、後台 IP 白名單 |

### 1.2 需求編號索引（供 RTM 與 SA/SD 參照）

#### 功能需求（Functional Requirements）

| 需求編號 | 名稱 | P0 範圍 | P1 / P2 預留 |
| :--- | :--- | :--- | :--- |
| `IAM-FR-001` | 訪客邊界 | 僅可瀏覽與搜尋公開商品；加入購物車前須登入 | P1：匿名購物車與登入後合併 |
| `IAM-FR-002` | 買家註冊與 Email 驗證 | 先驗證 Email（須設定 TTL 24h）再設定密碼（D21）；重寄僅受同帳號 60 秒冷卻（不回 429，D4）；P0 註冊頁可提示 Email 已存在（D10）；首次受保護 API 建 `accounts` | P1/P2：第三方 OAuth 登入、手機簡訊驗證 |
| `IAM-FR-003` | 登入、暴力破解保護與 MFA | 單帳號連錯 5 次鎖 15 分鐘（D3 登入頁固定提示）；入口層單 IP 每 5 分鐘 20 次合併表單 POST 限流回 `429`（D1）；Access Token 270 秒（+30s 誤差 ≤ 5m）；內部強制 MFA、買家選配 | P1/P2：買家 SPA 自助 MFA 管理、風險觸發式 MFA |
| `IAM-FR-004` | 密碼變更／重設與裝置登出 | 改密與忘記密碼重設皆保留目前裝置（重設限同已登入瀏覽器）、撤銷其他裝置（D7）；已發 Access Token 最長留存 270s+30s（≤ 5 分鐘，D6）；忘記密碼為 Keycloak 託管頁（非後端 API） | — |
| `IAM-FR-005` | 內部人員開帳與生命週期 | 關閉公開註冊；`SUPER_ADMIN` 開帳指派角色；不產臨時密碼，由邀請信連結設密＋綁定 MFA；Bootstrap 首位 `SUPER_ADMIN`；遺失 MFA 走維運 Runbook 重設（D20） | P2：員工群組與批次入離職整合 |
| `IAM-FR-006` | 角色與權限管理防呆 | 限 `SUPER_ADMIN` 管理並獨佔 6 項保留權限；禁自我提權／改己持角色權限（`403 SELF_ROLE_CHANGE_FORBIDDEN`，優先於最後一位檢查）；禁停用／降權最後一位 `ACTIVE` `SUPER_ADMIN`（同交易加鎖回 `409`，附復原路徑）；高風險必填 `reason`（5–500 字元） | P2：雙人覆核（Maker-Checker）、後台 IP 白名單 |
| `IAM-FR-007` | 帳號停權與離職停用即時生效 | 每次請求查核 `mercato_iam` 狀態 0 秒即時阻擋（`403 ACCOUNT_NOT_ACTIVE`）；撤銷工作於同交易寫入並持續重試（上限間隔 30 秒，5 分鐘為告警門檻）；買家進行中訂單不自動取消 | — |
| `IAM-FR-008` | 買家主動註銷 | **P0 僅定規格**（資料模型與邊界預留） | **P1 實作**：未完成訂單／退換貨鑑賞期檢核、終態 `DEACTIVATED`＋`anonymized_at`、原 Email 是否可重用留待 P1 決定、保留歷史帳務 |
| `IAM-FR-009` | 安全審計日誌（Audit Log） | 必記認證（含 `REGISTER`、改密／重設皆記 `PASSWORD_CHANGED`）、帳號、權限異動事件；不存在帳號登入失敗不入 `audit_logs`（D12）；IP 與 User-Agent 存分表保留 180 天（D13）；限 `SUPER_ADMIN`（P2 含 `FINANCE_AUDITOR`）檢視，`OPS_ADMIN` 不可看（D15） | P2：外部 SIEM 匯出與長週期歸檔 |

#### 非功能需求（Non-Functional Requirements）

| 需求編號 | 類別 | 核心目標 |
| :--- | :--- | :--- |
| `IAM-NFR-001` | 安全性與最小權限 | 雙 Realm 與 DB 複合外鍵雙重隔離、預設拒絕、權限點授權、即時撤權 |
| `IAM-NFR-002` | 審計不可否認性與防洩漏 | Append-Only 審計表（Trigger 禁刪改）、零敏感資料寫入、失敗告警 |
| `IAM-NFR-003` | 可擴充性 | 新增角色不改 Schema；`scope_type` 預留店鋪與未來多倉庫維度 |
| `IAM-NFR-004` | 異常與邊界處理 | RFC 9457 統一錯誤格式、防帳號列舉、跨人資源統一回 `404` |
| `IAM-NFR-005` | 可觀測性與告警需求 | 對接 Grafana LGTM：暴力破解、異常停權、審計失敗與敏感資料攔截告警 |

---

## 二、系統角色與帳號隔離（A 節定案）

### 2.1 四大系統角色群組與階段啟用對照

| 角色群組 | 角色名稱 | 建議角色代碼 | 所屬 Realm / 類型 | P0 狀態 | 職責摘要與演進說明 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **1. 前台** | 訪客（Guest） | `GUEST`（匿名） | 無（未認證） | **P0 啟用** | 僅瀏覽與搜尋公開商品、分類；不可操作購物車與結帳 |
| **1. 前台** | 買家（Buyer） | `BUYER` | `mercato-buyer` | **P0 啟用** | 註冊、登入、管理個人購物車、結帳、付款、查詢與取消個人訂單 |
| **2. 賣家端** | 賣家擁有者（Seller Owner） | `SELLER_OWNER` | `mercato-buyer` | **P2 啟用**（P0 預留） | 管理自有店鋪（`seller_id`）商品、訂單、退款與店鋪成員。P0 自營店由內部 `OPS_ADMIN` 代管 |
| **2. 賣家端** | 賣家營運人員（Seller Staff） | `SELLER_STAFF` | `mercato-buyer` | **P2 啟用**（P0 預留） | 依賣家擁有者授權管理指定店鋪商品與出貨 |
| **3. 平台端** | 超級管理員（Super Admin） | `SUPER_ADMIN` | `mercato-staff` | **P0 啟用** | 最高權限：內部開帳、角色與權限管理、帳號停權／停用、高風險維運操作（如 Outbox 重送） |
| **3. 平台端** | 平台營運（Ops Admin） | `OPS_ADMIN` | `mercato-staff` | **P0 啟用** | 日常營運：管理 P0 單一自營賣家商品、庫存、出貨與訂單處理；不含 IAM 角色管理、高風險系統重送，且**不可檢視安全審計日誌（`audit_logs`，D15）** |
| **3. 平台端** | 客服（Customer Support） | `CUSTOMER_SUPPORT` | `mercato-staff` | **P2 啟用**（P0 預留） | 查詢買家訂單、協助異常排除與客訴處理；無權更改系統權限與帳務設定 |
| **3. 平台端** | 財務／稽核（Finance / Auditor） | `FINANCE_AUDITOR` | `mercato-staff` | **P2 啟用**（P0 預留） | 唯讀檢視對帳報表、退款紀錄與安全審計日誌 |
| **3. 平台端** | 倉儲／物流（Warehouse / Fulfillment） | `WAREHOUSE_STAFF` | `mercato-staff` | **P2 啟用**（P0 預留） | 檢貨、包裝、填入物流單號與回報出貨狀態 |
| **4. 非人類角色** | 系統服務（System / Service Account） | `SYSTEM_SERVICE` | 內部排程／Client Credentials | **P0 啟用** | 系統背景排程（如逾時關單、孤兒預留清理、Outbox Relay）與未來微服務間呼叫 |
| **4. 非人類角色** | 外部回呼（External Webhook） | `EXTERNAL_WEBHOOK` | HMAC／簽章驗證（非使用者 JWT） | **P0 啟用** | 外部系統非同步通知（如金流商付款／退款回呼），採獨立簽章與冪等驗證，不走使用者登入流程 |

> **與既有 P0a 第 4 項命名對齊說明**：`mercato.md` 第十一節第 4 項初版所稱之員工角色 `ADMIN` 與 `OPERATOR`，於本正式 IAM 規格中對應為 `SUPER_ADMIN` 與 `OPS_ADMIN`；SA/SD 與後端實作進行資料驅動 RBAC 演進時，應以本文件之權限點（Permission）為授權依據並平滑銜接。

### 2.2 帳號隔離原則（雙層強制隔離）

1. **身份提供者層隔離（Keycloak Dual Realms）**：
   - **`mercato-buyer`**：專供外部使用者（買家；P2 起亦承載第三方賣家帳號）。開放買家自助註冊與 Email 驗證，Token 的 `iss`（Issuer）與 `aud`（Audience）嚴格限定為買家端。
   - **`mercato-staff`**：專供平台內部人員（`SUPER_ADMIN`、`OPS_ADMIN` 及未來預留內部角色）。**徹底關閉公開註冊**，強制啟用 MFA，與外部帳號之密碼策略、Session 壽命與憑證完全獨立。
   - 跨 Realm Token 拒絕：攜帶 `mercato-buyer` 有效 Token 存取 `/api/v1/admin/**` 或攜帶 `mercato-staff` Token 存取僅限買家的前台 API，一律回傳 `403 FORBIDDEN`（而非 `401`）。

2. **資料庫層硬隔離（`mercato_iam` 複合外鍵約束）**：
   - 所有帳號資料與角色定義均須明確標註 `realm_type`（如 `BUYER` vs `STAFF`）。
   - 帳號與角色的關聯表（例如 `user_roles` / `account_role_assignments`）必須透過**複合外鍵**同時參照 `(account_id, realm_type)` 與 `(role_id, realm_type)`，由 PostgreSQL 引擎層**物理禁止**將內部角色指派給外部帳號，或將外部角色指派給內部帳號，避免程式漏洞導致越權指派。

### 2.3 資料驅動 RBAC 原則

1. **權限點檢查（Permission-Based Authorization）**：
   - 角色（Role）、權限點（Permission）與角色－權限對應關係一律存為 `mercato_iam` 資料庫資料。
   - 應用程式碼（Controller / Service / Security Guard）**僅檢查具語意的權限點**（例如 `order:ship`、`catalog:product:write`、`outbox:event:replay`、`iam:role:manage`、`iam:account:suspend`），**嚴禁在業務邏輯中寫死角色名稱**（如 `hasRole("OPS_ADMIN")`），確保後續新增客服、財務或倉儲角色時不需改動既有授權框架。
2. **授權範圍維度（`scope_type`）**：
   - 角色指派需支援範圍欄位 `scope_type` 與對應的 `scope_id`：
     - `PLATFORM`（`scope_id = NULL`）：全平台有效，適用於 `SUPER_ADMIN`、`OPS_ADMIN` 等平台角色。
     - `SELLER`（`scope_id = seller_id`）：限定於單一店鋪有效，P0 預留模型、P2 開放第三方賣家入駐時啟用，確保賣家僅能操作所屬 `seller_id` 的商品與訂單。
     - 未來擴充預留：可不改表結構新增 `WAREHOUSE`（`scope_id = warehouse_id`）等多倉庫範圍類型。

---

## 三、功能需求（FR）與業務規則（B + C 節定案）

### `IAM-FR-001`：訪客邊界（P0 實作；匿名購物車留 P1）

- **需求描述**：未登入的訪客（Guest）僅允許瀏覽與搜尋公開上架的商品與分類資訊，任何涉及個人狀態或交易的操作皆須先完成登入。
- **業務規則**：
  1. **公開路徑白名單**：P0 僅開放 `GET /api/v1/products/**`、`GET /api/v1/search/**`、`GET /api/v1/products/categories` 與 `/actuator/health/**`（API 文件僅限本機開發環境公開）。未明確宣告為公開的路徑一律採**預設拒絕（Default Deny）**。
  2. **購物車與結帳門檻**：訪客呼叫購物車（`/api/v1/cart/**`）或結帳（`/api/v1/checkouts`）等需認證 API 時，後端回傳 `401 UNAUTHENTICATED`，前端應引導至登入流程。
  3. **P1 預留**：匿名購物車（LocalStorage / 匿名 Session）與登入後自動合併至買家購物車，明確延至 P1 實作；P0 不保存任何匿名購物車狀態。

### `IAM-FR-002`：買家註冊與 Email 驗證（P0 實作；OAuth／簡訊驗證留 P1 / P2）

- **需求描述**：外部買家可於 `mercato-buyer` 註冊帳號，並須先完成 Email 所有權驗證再設定密碼，確保帳號歸屬正確並防止預註冊佔號。
- **業務規則**：
  1. **註冊流程——先驗證 Email、再設定密碼（D21）**：P0 採 Keycloak 預設新註冊流程，買家提交 Email 後先由 Keycloak 寄送驗證信，**完成 Email 驗證後再設定密碼**（由 Keycloak `mercato-buyer` 承載認證與密碼雜湊）；此流程可避免未驗證前即預註冊佔號（account hijacking）及繞過 60 秒重寄冷卻之風險。Email 不分大小寫正規化且於 `mercato-buyer` 內唯一。
  2. **P0 重複 Email 顯示權衡（D10）**：P0 註冊頁面於 Email 已存在時**可顯示該 Email 已被註冊**（列為已核准之 P0 權衡，搭配入口層 IP 限流降低大量探測風險）；登入與忘記密碼流程仍維持嚴格防帳號列舉。
  3. **未驗證帳號嘗試登入處理（D21）**：尚未完成 Email 驗證與設密之帳號無法取得正式登入 Session / Access Token；若使用者嘗試以該 Email 登入，系統僅回傳**通用帳密錯誤訊息**（不明示未驗證狀態），並於登入頁面提供固定提示文字，引導尚未完成註冊驗證之使用者點擊「忘記密碼」以重新取得設定連結。
  4. **驗證連結時效與重寄限流（D4）**：
     - Email 驗證連結有效時間（TTL）須顯式設定為 **24 小時**（**非 Keycloak 預設值**；Keycloak 實際預設為 5 分鐘，須於 Realm 設定 `actionTokenGeneratedByUserLifespan.verify-email=86400`，而忘記密碼重設信維持 5 分鐘；單次使用）。
     - 移除「每小時上限 5 次」規則，重寄驗證信**僅受同帳號 60 秒重寄冷卻（cooldown）限制**（不計入入口層 IP 表單限流）；Keycloak 60 秒冷卻期間僅於頁面顯示剩餘秒數，**不回傳 `429`**。
  5. **帳號主檔建立時機**：買家完成驗證並設定密碼後，於**首次呼叫受保護 API** 時由後端即時於 `mercato_iam` 建立對應之買家主檔（`accounts`）與預設 `BUYER` 角色關聯（登入當下 Keycloak 不查 `mercato_iam`）。
  6. **P1 / P2 預留**：第三方 OAuth（Google / Apple 等）社交登入留 P1，手機號碼簡訊驗證（SMS OTP）留 P2。

### `IAM-FR-003`：登入、暴力破解保護與 MFA（P0 實作）

- **需求描述**：系統須防範密碼暴力破解攻擊，並針對內外部帳號套用分級多因素驗證（MFA）策略。
- **業務規則**：
  1. **帳號暴力破解鎖定與入口 IP 限流（D1）**：
     - **帳號層鎖定**：同一帳號連續密碼輸入錯誤達 **5 次** 時，由 Keycloak Brute Force Protection 自動鎖定 **15 分鐘**。
     - **IP 層限流基線**：每來源 IP **每 5 分鐘上限 20 次**，於入口／閘道層（Ingress / Gateway）實施（由 DevOps 協調建置與觀測調校），超限由入口層回傳 `429`（不適用 RFC 9457 ProblemDetail）。計次範圍為**登入（含 OTP／MFA）、註冊、忘記密碼之表單提交 POST 請求合併計算（不論成功或失敗）**；頁面載入（GET）、靜態檔案、Token Refresh 及重寄驗證信連結**不計入**。
  2. **鎖定狀態不對外明示（D3）**：帳號鎖定期間即使輸入正確密碼亦拒絕登入，但登入錯誤回應**不得明示「帳號已鎖定」**（統一回傳通用帳密錯誤訊息以防帳號列舉）；登入頁面應顯示固定引導文字（說明多次失敗可能暫時鎖定，請稍候再試或使用忘記密碼）。
  3. **鎖定計數重設與解鎖規則**：登入成功或 15 分鐘鎖定時間屆滿後自動解鎖並將失敗計數歸零；必要時亦得由具權限之 `SUPER_ADMIN` 依流程人工解鎖並寫入審計紀錄。
  4. **內部人員強制 MFA**：`mercato-staff` 所有帳號**強制啟用 MFA**（P0 採標準 TOTP Authenticator App），未完成 MFA 綁定者不可取得後台操作權限。
  5. **買家選配 MFA**：`mercato-buyer` 一般買家於 **P0 為選配（不強制）**，買家自助管理 MFA 之 SPA 介面排程於 **P1** 提供。
  6. **Token 規格**：Access Token 預設有效時間為 **270 秒**，驗證時須檢核 `iss`、`aud` 與簽章，容許 30 秒時鐘誤差（**270 秒＋30 秒誤差＝合計最長 5 分鐘**）。

### `IAM-FR-004`：密碼變更／重設與裝置登出（P0 實作）

- **需求描述**：使用者變更密碼、透過忘記密碼重設密碼，或主動執行登出時，系統須確實撤銷對應的登入工作階段，避免憑證外洩後持續被濫用。
- **業務規則**：
  1. **變更密碼與忘記密碼重設——保留目前裝置、撤銷所有其他裝置（D7）**：無論是「已登入狀態修改密碼」或「透過忘記密碼完成重設」，透過 Keycloak「設定新密碼」頁固定送出 `logout-sessions=on`，保留目前裝置 Session 並立即撤銷所有其他裝置之 Keycloak Session 與 Refresh Token；其中**忘記密碼重設僅於同一個已登入的瀏覽器完成時才可能保留該裝置，其餘所有裝置均立即失效**。已簽發之其他裝置 Access Token 最長仍可能於剩餘效期（**270 秒＋30 秒時鐘誤差＝合計最長 5 分鐘**）內有效（D6）。
  2. **登出目前裝置**：P0 由 Keycloak 託管頁提供單一裝置登出，僅撤銷當前裝置對應的 Session / Refresh Token，不影響其他裝置。
  3. **登出所有裝置與 Token 生效邊界（D6）**：
     - P0 提供「登出所有裝置（Revoke All Sessions）」功能，立即撤銷該帳號於 Keycloak 的全部活躍 Session 與 Refresh Token，並留下審計紀錄。
     - **P0 生效邊界（D6）**：執行「登出所有裝置」或密碼變更／重設後，Refresh Token 立即失效，但**已簽發之 Access Token 最長仍可於剩餘效期（270 秒＋30 秒時鐘誤差＝合計最長 5 分鐘）內有效**直到自然過期。相對地，帳號停權／員工離職停用（`IAM-FR-007`）仍維持透過每次請求查核 `mercato_iam` 狀態達成 **0 秒即時阻擋**。
  4. **忘記密碼為 Keycloak 託管頁（非後端 API）**：忘記密碼流程完全由 Keycloak 託管頁面承載，**不建立後端忘記密碼 API**；送出請求時不論 Email 是否存在，皆呈現一致的提示訊息，避免洩漏註冊名單。

### `IAM-FR-005`：內部人員開帳與生命週期（P0 實作）

- **需求描述**：內部人員帳號屬於高權限資產，須由最高管理員集中控管開帳、角色指派、首次啟用與 MFA 遺失復原流程。
- **業務規則**：
  1. **關閉公開註冊**：`mercato-staff` 嚴禁任何自助註冊端點或頁面。
  2. **集中開帳與指派**：內部人員帳號一律由 `SUPER_ADMIN` 建立，建立時同步指定所屬角色（如 `OPS_ADMIN`、`SUPER_ADMIN`）與授權範圍（`scope_type`）。
  3. **不產生臨時密碼，由邀請信連結設定密碼＋綁定 MFA（Required Actions）**：開帳時**不產生臨時密碼**、管理員不經手密碼；由系統寄發邀請／設定信，新進內部人員點擊信件連結後直接「設定密碼」並「綁定 MFA（TOTP）」，兩項皆完成後方可進入後台系統。
  4. **首位 `SUPER_ADMIN` 初始化（Bootstrap）**：系統初次部署時，由受控的初始化流程（Bootstrap Script / 啟動期一次性 Seed，透過安全環境變數或一次性憑證）建立第一位 `SUPER_ADMIN`。該流程須具備**冪等性**，若系統已存在任何 `SUPER_ADMIN` 則自動略過，且首位管理員首次啟用同樣須設定密碼與綁定 MFA。
  5. **內部人員遺失 MFA 裝置之 P0 處置（D20）**：P0 階段若內部人員遺失 MFA 裝置，由維運人員依據標準 Runbook（詳見 `docs/iam/operations-baseline.md`）透過可信管道核實身分後，於受控管理介面手動移除遺失裝置之 MFA 綁定、撤銷既有工作階段，並強制該員工重新綁定 TOTP 後方可恢復後台存取。因 **Keycloak 事件不攜帶操作原因（`reason`）、工單編號或 `User-Agent`**，重設原因與工單編號須完整留存於**維運工單**中，Keycloak 管理事件則透過事件拉取寫入 `audit_logs`；工單與審計紀錄均嚴禁附上 QR 碼、種子碼或一次性驗證碼。

### `IAM-FR-006`：角色與權限管理防呆（P0 實作；Maker-Checker 與 IP 白名單留 P2）

- **需求描述**：系統須對高風險的權限異動與管理員維護提供內建防呆規則，避免誤操作導致系統鎖死或內賊自我提權。
- **業務規則**：
  1. **唯一管理權限與 6 項 `SUPER_ADMIN` 保留權限**：
     - 僅具備 IAM 角色管理權限之 `SUPER_ADMIN` 可建立／修改角色權限、指派／移除內部人員角色及管理帳號狀態。
     - 以下 **6 項保留權限點（Reserved Permissions）專屬於 `SUPER_ADMIN`**，不可指派予任何自訂角色或非 `SUPER_ADMIN` 角色（API 與資料庫約束雙重阻擋，違者回傳 `409 RESERVED_PERMISSION`）：
       - `iam:role:manage`
       - `iam:account:create`
       - `iam:account:disable`
       - `iam:account:suspend`
       - `iam:account:unlock`
       - `payment:refund:manual_settle`
     - 建立或修改員工角色時，若含買家專屬權限（`*:own:*`），整筆回 `400 INVALID_REQUEST`，不寫入角色或審計紀錄。
  2. **禁止自我提權／改己持角色權限與檢查優先順序（No Self-Privilege Escalation）**：
     - 任何帳號（含 `SUPER_ADMIN`）皆禁止**修改自己所屬的角色清單，或修改自己持有角色的權限點**，違者一律回傳 **`403 SELF_ROLE_CHANGE_FORBIDDEN`**。
     - **優先順序規則**：自我角色異動檢查**優先於**「最後一位 `SUPER_ADMIN`」檢查——即使操作者為系統中最後一位 `SUPER_ADMIN`，嘗試移除自己的 `SUPER_ADMIN` 角色亦回傳 **`403 SELF_ROLE_CHANGE_FORBIDDEN`**；僅當具備合法權限之 `SUPER_ADMIN` 執行停用（含停用自己）或對他人降權並觸及最後一位保護時，方回傳 `409 CONFLICT`（`LAST_SUPER_ADMIN`）。
  3. **禁止移除最後一位 `ACTIVE` `SUPER_ADMIN`、併發原子性與復原路徑**：
     - 系統在執行「停用帳號」或「移除／降級 `SUPER_ADMIN` 角色」前，必須於**同一資料庫交易內搭配列鎖或諮詢鎖（row / advisory locking，例如 `SELECT ... FOR UPDATE` 鎖定 `SUPER_ADMIN` 角色列）**原子性地完成人數檢核與角色／狀態異動。
     - 最後一位 `SUPER_ADMIN` 的計算以 **`ACTIVE` 狀態**為準：若扣除目標後系統中處於 `ACTIVE` 的 `SUPER_ADMIN` 將歸零（含併發請求搶輸），一律拒絕操作並回傳 **`409 CONFLICT`**（`LAST_SUPER_ADMIN`）。
     - **防鎖死提醒與復原路徑（D14）**：停用 `SUPER_ADMIN` 或移除其角色成功時，回應帶 `CHECK_REMAINING_SUPER_ADMIN_LOGIN` 提醒立即確認其餘管理員可正常登入；若仍發生所有 `SUPER_ADMIN` 均無法登入之極端情況，依維運復原手冊（`docs/iam/operations-baseline.md`／D14，含重寄設定信與受控復原程序）處置並留存審計紀錄。
  4. **高風險操作必填原因（`reason`）與嚴格長度檢核**：
     - 以下管理操作必須於請求中提供操作原因 `reason`，系統須先**去除前後空白（trim）**，驗證長度介於 **5 至 500 字元（含）**；不符長度（空白、少於 5 字元或超過 500 字元）一律回傳 **`400 INVALID_REQUEST`**，**嚴禁靜默截斷（never silently truncated）**，通過驗證後方可寫入審計日誌：
       - 建立內部人員帳號（開帳）
       - 重寄內部人員設定信
       - 人工解鎖受暴力破解鎖定之帳號
       - 建立角色、調整角色所含權限點
       - 指派或移除人員角色
       - 停用／啟用內部人員帳號
       - 停權／解封買家帳號
  5. **P2 擴充預留**：高風險權限異動與大量停權的「雙人覆核（Maker-Checker）」工作流，以及後台 `/api/v1/admin/**` 的「IP 白名單」限制，列為 P2 擴充項目。

### `IAM-FR-007`：帳號停權與離職停用即時生效（P0 實作）

- **需求描述**：當內部人員離職停用或買家因違規遭停權時，存取權限必須即時失效，不得等待 270 秒（+30s 誤差）Access Token 自然過期；同時需妥善界定買家進行中訂單的履約行為與 Keycloak 撤銷同交易寫入與重試機制。
- **業務規則**：
  1. **雙軌即時撤權與同交易寫入撤銷工作**：
     - **`mercato_iam` 狀態即時生效（0 秒阻擋）**：執行內部人員停用（`DISABLED`）或買家停權（`SUSPENDED`）並提交資料庫交易後，**每次受保護的 API 請求**（驗證 JWT 簽章與期限通過後）即時查核 `mercato_iam` 帳號狀態；一旦狀態非 `ACTIVE`（例如 `DISABLED`、`SUSPENDED`、`DEACTIVATED`），立即阻擋該請求並回傳 **`403 ACCOUNT_NOT_ACTIVE`**，**不等 Access Token 到期**（Refresh／重新登入後存取受保護 API 亦會立即受 `mercato_iam` 狀態阻擋）。
     - **同交易寫入 Keycloak 撤銷工作與持續重試**：停權／停用之 Keycloak 撤銷工作必須與帳號狀態異動**在同一資料庫交易內寫入**（防止交易提交後程式當機導致撤銷工作遺失）。背景同步 Worker 接手呼叫 Keycloak Admin API 停用帳號並撤銷全部活躍 Session／Refresh Token；失敗時持續重試（退避重試間隔**上限 30 秒**，不放棄重試）。待同步逾 **5 分鐘為維運告警門檻**（而非 SLA 保證，詳見 `IAM-NFR-005` 與 `docs/iam/operations-baseline.md`）。
  2. **買家停權對訂單之業務規則**：
     - 買家帳號遭停權後，**立即禁止登入、加入購物車與建立新訂單**。
     - **已成立或已付款的進行中訂單不自動取消**：為維護交易完整性與避免非預期退款糾紛，既有進行中訂單維持原狀態照常履約，或由平台營運（`OPS_ADMIN`）依個案人工介入取消與退款。
  3. **解封／復用**：僅具權限的內部管理員可填寫有效 `reason`（5–500 字元）執行解封／重新啟用，操作完整寫入審計日誌。

### `IAM-FR-008`：買家主動註銷（P0 定規格、P1 實作）

- **需求描述**：買家有權依法規（如個資保護與遺忘權）主動申請註銷帳號，但在保障交易完整性與財務稽核前提下，須滿足前置條件並採去識別化處理。
- **實作時程**：**P0 僅完成規格定義與資料狀態預留**（帳號終態預留 `DEACTIVATED` 並搭配 `anonymized_at` 時間戳欄位），完整 API 與 UI 流程於 **P1 實作**。
- **業務規則**：
  1. **未完成訂單前置阻擋**：系統須先查詢 `ordering` 模組公開 API，確認該買家不存在任何「未完成訂單（active orders）」，涵蓋**進行中訂單**（`PENDING_PAYMENT`、`PAID`、`PREPARING`、`SHIPPED`、`CANCELLING` 退款處理中）以及**未結案之退換貨／鑑賞期案件**（如 `DELIVERED` 鑑賞期內或尚有開啟中退換貨流程，依 `ordering` 模組規則判定）。若仍有任一未完成案件，**禁止註銷**並回傳 `409` 明確錯誤原因，提示買家待結案後再申請。
  2. **終態 `DEACTIVATED`＋個人資料去識別化（Anonymization）**：符合條件並經買家二次確認（重新輸入密碼／驗證）後：
     - 撤銷該帳號全部 Keycloak Session 並刪除／停用 Keycloak 登入憑證。
     - 於 `mercato_iam` 將帳號轉入**終態 `DEACTIVATED`** 並寫入 **`anonymized_at`** 時間戳，直接將 Email 與顯示名稱（`display_name`）清除為空值（`null`），其餘個人可識別資料（如電話、地址等）亦同步清除或去識別化（不使用含帳號 ID 的假 Email）。
     - **原 Email 是否允許重複註冊（留待 P1 決定）**：強制禁止重複使用原 Email 需額外保留可比對資料（例如雜湊值），與不可逆去識別化原則存在取捨衝突，故此規則**留待 P1 實作前拍板決定**。
  3. **歷史交易與帳務保留**：歷史訂單、付款、退款與安全審計紀錄**不得物理刪除**，僅以匿名化之 `customer_id` 關聯保留，確保財務對帳、稅務申報與稽核軌跡完整。

### `IAM-FR-009`：安全審計日誌（Audit Log）（P0 實作）

- **需求描述**：系統必須完整、不可竄改地記錄所有關鍵安全與權限異動事件，作為資安事件調查、法遵稽核與責任歸屬之依據。
- **必記事件清單與排除邊界**：
  1. **認證與註冊類**：買家註冊完成（`REGISTER`）、既有帳號之登入成功（`LOGIN`）、登入失敗（含暴力破解觸發鎖定）、登出目前裝置、登出所有裝置。
     - **不存在帳號登入失敗排除（D12）**：針對系統中**不存在的帳號**之登入失敗嘗試，**僅寫入應用程式／存取日誌（application / access logs）與監控指標，不寫入 `audit_logs`**，避免撞庫掃描灌爆審計資料表。
  2. **憑證與 MFA 類**：密碼變更與忘記密碼重設（兩者皆統一記為 **`PASSWORD_CHANGED`**）、MFA 綁定／變更／重設（員工遺失裝置之 MFA 重設由維運人員依 D20 Runbook 執行並留存審計）。
  3. **帳號生命週期類**：內部人員帳號建立、內部帳號停用／啟用、買家帳號停權／解封、（P1）買家主動註銷。
  4. **角色與權限類**：角色建立／修改、角色權限點增刪、人員角色指派／移除。
  5. **後台受拒操作**：已認證使用者存取後台被拒（`403`、`404`、`409`）須以獨立交易（`REQUIRES_NEW`）記錄審計；未認證請求（`401`）則寫入結構化日誌與指標，避免遭惡意灌爆審計資料表。
- **必記欄位與狀態快照規則**：
  - 事件唯一識別碼（UUIDv7）、發生時間（UTC，由應用層 `Clock` 傳入）
  - 操作者資訊（`actor_id`、`actor_realm`；來源 IP 與 User-Agent 存於獨立分表 `audit_client_info`）
  - 動作類型（`action`）、結果（`SUCCESS` / `DENIED` / `FAILED`）
  - 目標對象（`target_type`、`target_id`）
  - 異動前後狀態快照（`before_state`、`after_state`，採 JSONB 白名單欄位）；**非資料異動型事件（如登入、登出）之 `before_state` 與 `after_state` 一律留為 `null`**
  - 操作原因（`reason`，高風險操作必填，經 trim 後為 5–500 字元）與關聯追蹤碼（`correlation_id`、`traceparent`）
  - **Keycloak 事件欄位限制**：由 Keycloak 事件拉取寫入 `audit_logs` 之事件（如登入、登出、密碼重設、維運介面 MFA 重設）**不攜帶 `reason`、工單編號或 `User-Agent`**；涉及維運操作（如 D20 員工遺失 MFA 重設）之操作原因與工單編號須完整記錄於**維運工單**中。
- **審計日誌存取權限與 IP／User-Agent 分表保留期限（D13 / D15）**：
  - **檢視權限（D15）**：`audit_logs` 僅限 **`SUPER_ADMIN`**（以及 P2 啟用之 **`FINANCE_AUDITOR`**）檢視；**`OPS_ADMIN` 明確禁止存取 `audit_logs`**。
  - **IP 與 User-Agent 分表保留 180 天（D13）**：來源 IP 與 User-Agent 存於與 `audit_logs` 分離之獨立資料表（`audit_client_info`），**保留 180 天**後由排程定期清除，使 `audit_logs` 主體維持永久不可竄改（Append-Only），同時滿足個資屆期清理合規要求。
- **嚴格敏感資料禁令**：
  - 審計日誌（包含 `before_state`、`after_state`、`reason` 與結構化應用日誌）**嚴禁寫入**任何明文或雜湊密碼、Access Token、Refresh Token、ID Token、Authorization Header、完整 Cookie、MFA Secret／Recovery Codes 或金流卡號。
  - 業務寫入成功時，審計紀錄須在同一交易提交（業務回滾則不留下「成功」紀錄）；若審計寫入失敗，業務不得靜默忽略，且須遞增 `mercato_audit_write_failed_total` 並觸發告警。

---

## 四、非功能需求（NFR）

### `IAM-NFR-001`：安全性與最小權限

1. **雙層隔離**：Keycloak 雙 Realm（`mercato-buyer` / `mercato-staff`）搭配 `mercato_iam` 複合外鍵，杜絕跨端憑證混用與越權指派。
2. **最小權限與預設拒絕**：所有非公開白名單 API 預設拒絕；後端僅檢查細粒度權限點（如 `order:ship`），且買家僅能存取屬於自己 `customer_id` 的資源。
3. **Token 與金鑰容錯**：嚴格驗證 JWT 簽章、`iss`、`aud` 與過期時間（容許 30 秒時鐘誤差）；若無法取得 Keycloak JWKS 金鑰驗證 Token，一律回傳 `503 SERVICE_UNAVAILABLE`，**絕不降級放行**。
4. **即時撤權與授權查核效能基線**：請求層帳號狀態與權限點查核（對齊 `docs/design/iam.md` 單次主鍵／索引查詢設計，P0 不導入快取）**單次授權查核 p95 延遲目標 < 5 ms**，確保 0 秒即時阻擋不成為交易瓶頸。

### `IAM-NFR-002`：審計不可否認性與防洩漏

1. **不可竄改（Append-Only）**：`mercato_iam` 審計表須透過 PostgreSQL Trigger 強制阻擋任何應用程式層發起的 `UPDATE`、`DELETE` 與 `TRUNCATE` 操作（註：資料庫超級管理者層級防範屬 DBA / 雲端 KMS 與獨立日誌外送範疇）。
2. **審計 IP 與 User-Agent 分表 180 天留存與屆期清理（D13）**：來源 IP 與 User-Agent 存於獨立分表（`audit_client_info`）並以事件 ID 關聯，僅保留 **180 天**，屆期由排程刪除而不影響不可竄改之 `audit_logs` 事件主體；驗收時須確認逾期後無法再由事件回查 IP 與 User-Agent。
3. **零敏感資料外洩**：審計寫入元件須實作白名單序列化與關鍵字過濾守衛（Sanitizer），阻擋 `password`、`token`、`secret`、`cookie`、`authorization` 等欄位進入資料庫與日誌系統。
4. **防注入與輸入長度規範**：對審計欄位中的 `sub`、`user_agent` 等外部輸入執行控制字元過濾與長度上限處理以防 Log Injection；高風險操作之 `reason` 須於進入業務層前以 trim 後 5–500 字元嚴格驗證，不符者回傳 `400 INVALID_REQUEST`，嚴禁靜默截斷。

### `IAM-NFR-003`：可擴充性

1. **Schema 免異動擴充角色**：新增角色（如 P2 的 `CUSTOMER_SUPPORT`、`FINANCE_AUDITOR`、`WAREHOUSE_STAFF`、`SELLER_OWNER`、`SELLER_STAFF`）僅需透過資料遷移或管理 API 新增角色與權限點對應資料，**不需變更資料庫 Schema 或重寫授權核心程式碼**。
2. **多維度範圍預留**：`scope_type`＋`scope_id` 模型於 P0 支援 `PLATFORM`，P2 直接啟用 `SELLER`（綁定 `seller_id`），並保留日後擴充多倉庫（`WAREHOUSE`）或區域營運範圍的彈性，符合 `ADR-0001` 模組邊界原則（不跨 Schema 建外鍵，僅保存邏輯 ID）。

### `IAM-NFR-004`：異常與邊界處理

1. **統一錯誤格式**：所有認證、授權與 IAM 管理 API 錯誤一律遵循 `mercato.md` 規範，回傳 RFC 9457 `application/problem+json`，包含 `code` 與 `correlationId`。（**例外**：Keycloak 託管頁面與入口／閘道層（Ingress / Gateway）回傳之 `429` 限流回應，不適用 RFC 9457 ProblemDetail 格式。）
2. **防帳號列舉（Account Enumeration）與 P0 邊界（D3 / D10 / D21）**：
   - 登入失敗（含帳號不存在、密碼錯誤、尚未驗證 Email、帳號處於 15 分鐘鎖定期）與忘記密碼請求，一律回傳一致的通用錯誤／成功訊息，**不向外部明示帳號鎖定或未驗證狀態**；改於登入頁面提供固定引導提示（例如引導未完成驗證者點擊忘記密碼，或提示連續錯誤可能暫時鎖定）。
   - **P0 註冊頁權衡（D10）**：P0 買家註冊頁於 Email 已存在時允許顯示已存在提示，搭配入口層 IP 限流控管探測風險。
3. **防水平越權資訊洩漏**：已登入買家嘗試讀取或操作不屬於自己的資源時，一律回傳 `404 NOT_FOUND`，不透露該資源是否存在。
4. **標準錯誤碼對應與檢查優先序**：
   - 缺少必填欄位或 `reason` 經 trim 後長度不在 5–500 字元內：`400 INVALID_REQUEST`（嚴禁靜默截斷）
   - 未登入或 Token 無效／過期：`401 UNAUTHENTICATED`
   - 跨 Realm Token、權限點不足：`403 FORBIDDEN`
   - 帳號已停權／停用／註銷（非 `ACTIVE`）：`403 ACCOUNT_NOT_ACTIVE`
   - 自我提權（修改自身角色，或修改自己持有角色的權限點）：`403 SELF_ROLE_CHANGE_FORBIDDEN`（檢查**優先於** `409 LAST_SUPER_ADMIN`；即使為最後一位 `SUPER_ADMIN` 嘗試移除自身角色仍回 `403`）
   - 資源不存在或跨人存取：`404 NOT_FOUND`
   - 違反業務防呆（如具合法權限之 `SUPER_ADMIN` 嘗試停用／降權最後一位 `SUPER_ADMIN`、併發搶輸觸發最後一位保護、有未完成訂單申請註銷）：`409 CONFLICT` 搭配專屬業務錯誤碼（如 `LAST_SUPER_ADMIN`、`UNFINISHED_ORDERS`）
   - 觸發入口／閘道層 IP 限流（登入含 OTP／MFA、註冊、忘記密碼表單 POST 合併 20 次／5 分鐘；頁面載入、靜態檔案、Token Refresh 與重寄驗證信連結不計入）：由**入口／閘道層**回傳 `429`（不適用 RFC 9457 ProblemDetail；重寄驗證信僅受同帳號 60 秒冷卻限制，頁面顯示倒數，不回 `429`）
   - JWKS 金鑰不可用或授權查詢資料庫異常：`503 SERVICE_UNAVAILABLE`

### `IAM-NFR-005`：可觀測性與告警需求（對接 DevOps）

所有 IAM 關鍵指標與結構化日誌須接入 OpenTelemetry 與 Grafana LGTM（Prometheus / Mimir、Loki、Tempo），具體監控窗口、演練腳本、通知路由與員工遺失 MFA 裝置之 P0 處置 Runbook（D20）均對齊 `docs/design/iam.md` 與 `docs/iam/operations-baseline.md`。P0 基線告警規則如下：

| 告警類別 | 監控訊號／指標基線 | 觸發條件（對齊 `operations-baseline.md`） | 嚴重度 |
| :--- | :--- | :--- | :--- |
| **連續暴力破解／鎖定激增** | `mercato_iam_login_failed_total`、`mercato_iam_account_locked_total` | 5 分鐘內單一 IP 登入失敗 ≥ 20 次（Warning）；或全系統帳號鎖定 ≥ 5 次（Critical） | Warning / Critical |
| **異常大量停權／高頻角色異動** | `mercato_iam_account_status_changed_total`、`mercato_iam_role_changed_total` | 10 分鐘內停權／停用帳號 ≥ 10 筆，或同一窗口內未核准／高頻角色權限異動 ≥ 5 筆 | Critical |
| **Keycloak 停權同步延遲** | Keycloak 同步佇列最舊待處理工作延遲（對齊 `docs/design/iam.md` §5.2） | 最舊待同步工作 > 2 分鐘（Warning）；最舊待同步工作 > 5 分鐘（Critical；5 分鐘為告警門檻，非 SLA 保證） | Warning / Critical |
| **審計寫入失敗** | `mercato_audit_write_failed_total` ＋ `ERROR` 日誌 | 5 分鐘內增量 > 0（任何一筆即告警） | Critical |
| **敏感資料寫入攔截** | `mercato_iam_sensitive_field_blocked_total` ＋ `WARN/ERROR` 日誌 | 1 分鐘評估窗口內增量 > 0（零容忍，任何攔截或掃描命中即告警） | Critical |
| **JWKS 驗證不可用** | `mercato_iam_jwks_unavailable_total` | 1 分鐘內增量 > 0 | Critical |

> **維運與演練基線參照**：上述告警之合成事件驗證、缺失資料偵測、入口 IP 限流（20 次／5 分鐘）調校，以及內部人員遺失 MFA 裝置之人工重設 Runbook（D20），以 [`docs/iam/operations-baseline.md`](operations-baseline.md) 與 [`docs/design/iam.md`](../design/iam.md) 為準。

---

## 五、UML 圖表（Mermaid）

### 5.1 系統角色與操作邊界（Use Case 圖）

下圖呈現四大角色群組於 `mercato` 的操作邊界，明確標註 P0 啟用與 P1 / P2 預留功能：

```mermaid
flowchart LR
    %% 外部角色
    subgraph EXT["外部角色（前台與賣家端）"]
        GUEST(["訪客 Guest<br/>(P0)"])
        BUYER(["買家 Buyer<br/>(P0 · mercato-buyer)"])
        SELLER(["賣家擁有者 / 營運人員<br/>(P2 預留 · mercato-buyer)"])
    end

    %% 內部角色
    subgraph INT["內部角色（平台端 · mercato-staff）"]
        SUPER(["超級管理員 Super Admin<br/>(P0 · 強制 MFA)"])
        OPS(["平台營運 Ops Admin<br/>(P0 · 強制 MFA)"])
        STAFF_P2(["客服 / 財務稽核 / 倉儲物流<br/>(P2 預留 · 強制 MFA)"])
    end

    %% 非人類角色
    subgraph SYS["非人類角色"]
        SVC(["系統服務 System / Service<br/>(P0)"])
        WH(["外部回呼 External Webhook<br/>(P0 · 簽章驗證)"])
    end

    %% 系統邊界
    subgraph BOUNDARY["mercato 平台（IAM 與核心操作邊界）"]
        UC_BROWSE(("瀏覽與搜尋公開商品<br/>[IAM-FR-001]"))
        UC_REG(("註冊與 Email 驗證<br/>[IAM-FR-002]"))
        UC_AUTH(("登入 / 密碼管理 / 登出<br/>[IAM-FR-003, 004]"))
        UC_SHOP(("購物車 / 結帳 / 個人訂單<br/>[IAM-FR-001]"))
        UC_DELETE(("主動註銷帳號<br/>[IAM-FR-008 · P1]"))
        UC_SELLER_OPS(("單一店鋪商品與出貨<br/>[scope: SELLER · P2]"))

        UC_STAFF_ACCT(("內部開帳與角色指派<br/>[IAM-FR-005]"))
        UC_RBAC(("角色與權限管理防呆<br/>[IAM-FR-006]"))
        UC_SUSPEND(("帳號停權 / 離職停用<br/>[IAM-FR-007]"))
        UC_OPS_ADMIN(("自營商品 / 庫存 / 出貨管理<br/>[P0 營運]"))
        UC_AUDIT(("檢視審計日誌與對帳<br/>[IAM-FR-009]"))

        UC_BG(("背景排程：逾時關單 /<br/>Outbox Relay / 清理"))
        UC_PSP(("接收金流付款 / 退款回呼"))
    end

    %% 連線：外部
    GUEST --> UC_BROWSE
    GUEST --> UC_REG
    BUYER --> UC_BROWSE
    BUYER --> UC_AUTH
    BUYER --> UC_SHOP
    BUYER -. "P1 實作" .-> UC_DELETE
    SELLER -. "P2 啟用" .-> UC_AUTH
    SELLER -. "P2 啟用" .-> UC_SELLER_OPS

    %% 連線：內部
    SUPER --> UC_AUTH
    SUPER --> UC_STAFF_ACCT
    SUPER --> UC_RBAC
    SUPER --> UC_SUSPEND
    SUPER --> UC_OPS_ADMIN
    SUPER --> UC_AUDIT

    OPS --> UC_AUTH
    OPS --> UC_OPS_ADMIN

    STAFF_P2 -. "P2 啟用" .-> UC_AUTH
    STAFF_P2 -. "P2 啟用" .-> UC_AUDIT
    STAFF_P2 -. "P2 啟用" .-> UC_OPS_ADMIN

    %% 連線：非人類
    SVC --> UC_BG
    WH --> UC_PSP
```

### 5.2 Activity 圖 1：買家註冊（先驗 Email 再設密）、登入與暴力破解保護流程

對應 `IAM-FR-002`、`IAM-FR-003`、`IAM-FR-009`、`IAM-NFR-004`（含 D1、D3、D4、D5、D10、D12、D21）：

```mermaid
flowchart TD
    START(["開始：訪客進入 Keycloak 託管註冊或登入頁"]) --> CHOOSE{"選擇動作"}

    %% 註冊與驗證分支（D21：無密碼欄位 → 先驗 Email → 再設密碼）
    CHOOSE -- "註冊新帳號（無密碼欄位）" --> REG_SUBMIT["僅提交 Email<br/>(mercato-buyer，尚未設密碼；<br/>表單 POST 計入入口 IP 20 次 / 5 分鐘限流)"]
    REG_SUBMIT --> REG_VALID{"Email 格式與唯一性<br/>檢查通過？"}
    REG_VALID -- "否（格式錯或 Email 已存在）" --> REG_ERR["頁面回報錯誤<br/>(D10：P0 註冊頁顯示 Email 已存在，<br/>搭配入口 IP 限流)"]
    REG_ERR --> END_FAIL(["結束"])

    REG_VALID -- "是" --> SEND_VERIFY["Keycloak 寄送 Email 驗證信<br/>(TTL 24 小時，單次有效)"]
    SEND_VERIFY --> WAIT_VERIFY{"買家於 24h 內<br/>點擊驗證連結？"}
    WAIT_VERIFY -- "未收到：請求重寄" --> RESEND_RL{"同帳號 60 秒冷卻檢查<br/>(D4：僅受 60 秒冷卻限制，<br/>不計入入口 IP 限流)"}
    RESEND_RL -- "60 秒冷卻中" --> COOLDOWN_MSG["頁面顯示剩餘冷卻秒數<br/>(不回傳 429)"]
    COOLDOWN_MSG --> WAIT_VERIFY
    RESEND_RL -- "通過" --> RESEND_MAIL["重新寄送驗證信"]
    RESEND_MAIL --> WAIT_VERIFY

    WAIT_VERIFY -- "未完成驗證即離開並嘗試登入" --> LOGIN_START
    WAIT_VERIFY -- "連結有效且完成驗證" --> SET_PWD["買家設定帳號密碼<br/>完成註冊並寫入 REGISTER 審計 (D21)"]
    SET_PWD --> ISSUE_TOKEN

    %% 登入與暴力破解分支（Keycloak 不查 mercato_iam）
    CHOOSE -- "登入" --> LOGIN_START["提交 Email 與密碼<br/>(登入當下不查詢 mercato_iam)"]
    LOGIN_START --> IP_RL{"入口／閘道層 IP 限流通過？<br/>(D1：登入含 OTP/MFA、註冊、忘記密碼<br/>表單 POST 合併每 IP 20 次 / 5 分鐘)"}
    IP_RL -- "否" --> ERR_IP_429["入口層回傳 429 (不適用 RFC 9457)<br/>寫入應用／存取日誌與指標"]
    ERR_IP_429 --> END_FAIL

    IP_RL -- "是" --> ACCT_EXISTS{"帳號是否存在？"}
    ACCT_EXISTS -- "否 (D12)" --> APP_LOG_ONLY["僅寫入應用／存取日誌<br/>(不寫入 audit_logs)"]
    APP_LOG_ONLY --> GENERIC_ERR["回傳通用帳密錯誤訊息<br/>(D3/D21：不明示鎖定或未驗證，<br/>登入頁固定提示鎖定規則與忘記密碼)"]
    GENERIC_ERR --> END_FAIL

    ACCT_EXISTS -- "是" --> LOCK_CHK{"帳號目前是否處於<br/>15 分鐘鎖定期？"}
    LOCK_CHK -- "是" --> AUDIT_LOCKED["寫入登入失敗審計日誌<br/>(before/after = null) 與指標"]
    AUDIT_LOCKED --> GENERIC_ERR

    LOCK_CHK -- "否" --> VERIFY_CRED{"已完成 Email 驗證設密<br/>且密碼正確？"}
    VERIFY_CRED -- "否（含未驗證帳號）" --> INC_FAIL["失敗計數 + 1"]
    INC_FAIL --> REACH_5{"連續失敗達 5 次？"}
    REACH_5 -- "是" --> LOCK_15["鎖定帳號 15 分鐘<br/>(Keycloak Brute Force)<br/>寫入鎖定審計與指標"]
    LOCK_15 --> GENERIC_ERR
    REACH_5 -- "否" --> AUDIT_FAIL["寫入登入失敗審計日誌<br/>(before/after = null)"]
    AUDIT_FAIL --> GENERIC_ERR

    VERIFY_CRED -- "是" --> ISSUE_TOKEN["重設失敗計數為 0<br/>Keycloak 簽發 Access Token (270s，+30s 誤差 ≤ 5m) 與 Refresh Token<br/>(不查 mercato_iam；事件拉取寫入 LOGIN 審計)"]
    ISSUE_TOKEN --> API_CHK["首次／每次呼叫受保護 API：<br/>後端查核 mercato_iam（首次建立 accounts 主檔；<br/>非 ACTIVE 立即回 403 ACCOUNT_NOT_ACTIVE）"]
    API_CHK --> END_OK(["結束：完成登入與首次 API 建檔／授權查核"])
```

### 5.3 Activity 圖 2：內部人員停用／買家停權的即時阻擋與審計留痕流程

對應 `IAM-FR-006`、`IAM-FR-007`、`IAM-FR-009`、`IAM-NFR-002`：

```mermaid
flowchart TD
    START(["開始：管理員發起停用內部帳號或停權買家"]) --> AUTH_CHK{"已認證且具對應權限點？<br/>(允許停用自己，除非為最後一位 SUPER_ADMIN -> 409)"}
    AUTH_CHK -- "否" --> AUDIT_403["獨立交易寫入拒絕審計日誌<br/>回傳 403 FORBIDDEN"]
    AUDIT_403 --> END_STOP(["結束"])

    AUTH_CHK -- "是" --> REASON_CHK{"reason 經 trim 後長度<br/>介於 5–500 字元？"}
    REASON_CHK -- "否" --> ERR_400["回傳 400 INVALID_REQUEST<br/>(嚴禁靜默截斷)"]
    ERR_400 --> END_STOP

    REASON_CHK -- "是" --> TX_BEGIN["開啟資料庫交易：<br/>對目標帳號（及內部帳號之 SUPER_ADMIN 角色列）<br/>加列鎖／諮詢鎖並讀取 before_state"]

    TX_BEGIN --> TARGET_TYPE{"目標為內部人員且具<br/>SUPER_ADMIN 角色？"}
    TARGET_TYPE -- "是" --> GUARD_LAST{"扣除目標後是否將使<br/>ACTIVE SUPER_ADMIN 歸零？"}
    GUARD_LAST -- "是（含併發搶輸）" --> AUDIT_409["回滾交易並以獨立交易寫入拒絕審計<br/>回傳 409 LAST_SUPER_ADMIN"]
    AUDIT_409 --> END_STOP
    GUARD_LAST -- "否" --> UPDATE_STATUS

    TARGET_TYPE -- "否" --> UPDATE_STATUS["更新 mercato_iam 帳號狀態為<br/>DISABLED (員工) 或 SUSPENDED (買家)"]
    UPDATE_STATUS --> WRITE_JOB["同一交易寫入 Keycloak 撤銷工作<br/>(防止交易提交後當機遺失撤銷工作)"]
    WRITE_JOB --> WRITE_AUDIT["同一交易寫入安全審計日誌<br/>(actor, target, before/after, reason, correlationId)<br/>(嚴禁寫入密碼/Token/Cookie；IP 保留 180 天)"]
    WRITE_AUDIT --> AUDIT_OK{"審計寫入成功？"}
    AUDIT_OK -- "否" --> ROLLBACK["回滾整筆交易<br/>遞增 mercato_audit_write_failed_total 並告警<br/>回傳 500 INTERNAL_ERROR"]
    ROLLBACK --> END_STOP

    AUDIT_OK -- "是" --> TX_COMMIT["提交資料庫交易<br/>(mercato_iam 停權 0 秒生效)"]
    TX_COMMIT --> REVOKE_KC["背景同步 Worker 讀取撤銷工作並呼叫 Keycloak Admin API：<br/>停用帳號並撤銷全部既有 Session / Refresh Token"]
    REVOKE_KC --> KC_OK{"Keycloak 撤銷成功？"}
    KC_OK -- "否" --> RETRY_ALERT["持續重試（退避間隔上限 30 秒，不放棄）<br/>最舊待同步 > 2 分鐘 Warning / > 5 分鐘 Critical<br/>(5 分鐘為告警門檻，非 SLA 保證；DB 已阻擋受保護 API)"]
    KC_OK -- "是" --> ORDER_NOTE["買家停權不自動取消進行中訂單<br/>(由原流程履約或營運人工介入)"]
    RETRY_ALERT --> ORDER_NOTE

    ORDER_NOTE --> NEXT_REQ["後續請求攜帶尚未過期之 Access Token (270s+30s 誤差) 進站"]
    NEXT_REQ --> JWT_OK["驗證 JWT 簽章 / iss / aud 通過"]
    JWT_OK --> IAM_LOOKUP["即時查核 mercato_iam 帳號狀態 (p95 < 5 ms)"]
    IAM_LOOKUP --> BLOCK_NOW["狀態非 ACTIVE：立即阻擋並回傳 403 ACCOUNT_NOT_ACTIVE<br/>(0 秒阻擋，不等 Access Token 到期)"]
    BLOCK_NOW --> END_DONE(["結束：即時阻擋與審計完成"])
```

本圖省略部分檢查（例如取得鎖後再次確認操作者），細節以設計為準，見[系統設計 5.3](../design/iam.md#53-兩位-super_admin-互相停用)。

---

## 六、驗收標準與交棒清單

### 6.1 功能驗收標準（對應 `IAM-FR-001` ～ `IAM-FR-009`）

| 需求編號 | 驗收標準（Acceptance Criteria） |
| :--- | :--- |
| `IAM-FR-001` | 1. 訪客呼叫 `GET /api/v1/products/**`、`GET /api/v1/search/**` 成功回傳公開資料。<br/>2. 訪客呼叫 `POST /api/v1/cart/items`、`GET /api/v1/cart`、`POST /api/v1/checkouts` 皆回傳 `401 UNAUTHENTICATED`。<br/>3. 未明確列入公開白名單的任何新端點預設回傳 `401`（預設拒絕）。 |
| `IAM-FR-002` | 1. 買家於 `mercato-buyer` 採「先驗證 Email（須顯式設定 TTL 24h）再設定密碼」流程（D21）；未完成驗證前嘗試登入僅回通用帳密錯誤訊息，且登入頁顯示引導使用「忘記密碼」的固定提示。<br/>2. 重寄驗證信僅受同帳號 60 秒冷卻限制（頁面顯示倒數，**不回傳 `429`**，且不計入入口層 IP 限流，D4）。<br/>3. P0 註冊頁重複 Email 顯示已存在（D10）；完成驗證設密並**首次呼叫受保護 API** 後，於 `mercato_iam` 建立對應買家主檔（`accounts`）與 `BUYER` 角色。 |
| `IAM-FR-003` | 1. 同一帳號連續密碼錯誤 5 次後，第 6 次（即使密碼正確）在 15 分鐘內被鎖定拒絕，且錯誤訊息不明示帳號已鎖定、登入頁顯示固定引導（D3）；15 分鐘屆滿自動解鎖（或由 `SUPER_ADMIN` 人工解鎖）。<br/>2. 同一來源 IP 於 5 分鐘內合併計算登入（含 OTP／MFA）、註冊與忘記密碼表單提交 POST（不論成功或失敗）超過 20 次，由**入口／閘道層**回傳 `429`（D1）；頁面載入、靜態檔案、Token Refresh 與重寄驗證信連結不計入。<br/>3. 內部人員（`mercato-staff`）未綁定 MFA 無法取得正式後台存取權；一般買家於 P0 不強制 MFA（P1 提供 SPA 自助管理）。 |
| `IAM-FR-004` | 1. 帳號於裝置 A 與 B 同時登入；於裝置 A 執行「登出目前裝置」後，A 的 Session 失效、B 仍有效。<br/>2. 無論於裝置 A 執行「變更密碼」或「忘記密碼重設」，**目前裝置（A）皆維持登入**（其中忘記密碼重設僅於同一個已登入的瀏覽器完成時才可能保留該裝置），其餘所有裝置（B）的 Session 與 Refresh Token 立即失效（D7）；已簽發 Access Token 最長於剩餘效期（270 秒＋30 秒誤差＝最長 5 分鐘）內自然失效（D6）。<br/>3. 執行「登出所有裝置」後，全部 Refresh Token 立即失效，已簽發 Access Token 最長於剩餘效期（270 秒＋30 秒誤差＝最長 5 分鐘）內自然失效（D6）。<br/>4. 忘記密碼為 Keycloak 託管頁（非後端 API），輸入存在與不存在的 Email 皆顯示一致訊息。 |
| `IAM-FR-005` | 1. `mercato-staff` 無法進行公開自助註冊。<br/>2. `SUPER_ADMIN` 建立內部帳號並指派 `OPS_ADMIN` 後，不產生臨時密碼，該員工由邀請信連結直接設定密碼並綁定 MFA。<br/>3. 空資料庫啟動 Bootstrap 建立第一位 `SUPER_ADMIN`；重複執行 Bootstrap 不建立重複帳號也不覆蓋既有密碼。<br/>4. 員工遺失 MFA 裝置時，可依維運 Runbook（D20）完成核身、移除舊綁定、撤銷 Session、強制重綁 TOTP，並留存不含機敏值之工單與審計紀錄（重設原因與工單編號記於維運工單，Keycloak 事件不攜帶該等欄位）。 |
| `IAM-FR-006` | 1. `OPS_ADMIN` 呼叫角色或權限管理 API 回傳 `403 FORBIDDEN`；嘗試將 6 項 `SUPER_ADMIN` 保留權限加入自訂角色回傳 `409 RESERVED_PERMISSION`。<br/>2. 任何帳號（含 `SUPER_ADMIN`）嘗試修改自身角色或修改自己持有角色的權限點回傳 **`403 SELF_ROLE_CHANGE_FORBIDDEN`**；即使為最後一位 `SUPER_ADMIN` 嘗試移除自身 `SUPER_ADMIN` 角色，仍優先於最後一位檢查回傳 `403 SELF_ROLE_CHANGE_FORBIDDEN`。<br/>3. 具合法權限之 `SUPER_ADMIN` 嘗試停用（含停用自己）或對他人降權將使系統中 `ACTIVE` 的 `SUPER_ADMIN` 歸零，或兩筆併發請求搶輸時，回傳 **`409 CONFLICT`**（`LAST_SUPER_ADMIN`）且狀態不變。<br/>4. 高風險操作（含開帳、重寄設定信、人工解鎖、建立角色、調整角色權限、指派／移除角色、停用／啟用員工、停權／解封買家）省略 `reason`，或 trim 後長度小於 5 或大於 500 字元，回傳 `400 INVALID_REQUEST`（嚴禁靜默截斷）。 |
| `IAM-FR-007` | 1. 內部人員離職停用或買家停權後，即使持 1 秒前簽發且尚餘效期（270 秒＋30 秒誤差）的 Access Token 呼叫 API，仍 **0 秒立即**回傳 `403 ACCOUNT_NOT_ACTIVE`。<br/>2. Keycloak 撤銷工作與狀態異動於同一資料庫交易寫入（防止交易提交後當機遺失）；模擬 Keycloak 撤銷失敗時，`mercato_iam` 狀態仍立即生效，背景 Worker 持續重試（上限間隔 30 秒），最舊待同步逾 2 分鐘觸發 Warning、逾 5 分鐘觸發 Critical 告警（5 分鐘為告警門檻，非 SLA 保證）。<br/>3. 買家停權前已成立／已付款的進行中訂單維持原狀態，不會被自動取消；停權後發起新下單被拒。 |
| `IAM-FR-008` | **（P0 驗收規格與狀態預留；P1 驗收實作）**<br/>1. P0：DB 狀態模型已預留終態 `DEACTIVATED` 與 `anonymized_at` 欄位，以及跨模組未完成訂單檢核介面。<br/>2. P1：存在任一進行中訂單或未結案退換貨／鑑賞期案件時申請註銷回傳 `409 UNFINISHED_ORDERS`；無未完成案件時成功註銷，終態為 `DEACTIVATED` 並記錄 `anonymized_at`，直接將 Email 與顯示名稱清除為空值（`null`）並完成其餘 PII 去識別化、原 Email 是否可重複註冊留待 P1 決定（強制禁止重用需保留可比對資料，與不可逆去識別化存在衝突），歷史訂單與帳務紀錄完整保留。 |
| `IAM-FR-009` | 1. 買家註冊（`REGISTER`）、既有帳號登入成功（`LOGIN`）／失敗、登出、密碼變更與重設（兩者皆記 `PASSWORD_CHANGED`）、MFA 異動（含維運 D20 重設）、開帳／停用、角色權限異動、停權／解封皆產生對應審計紀錄，含 `actor`、`target`、`before`/`after`（非異動事件如登入／登出為 `null`）、`reason`、`correlationId`。<br/>2. 不存在帳號的登入失敗僅寫入應用／存取日誌，**不寫入 `audit_logs`**（D12）。<br/>3. `OPS_ADMIN` 嘗試查詢 `audit_logs` 回傳 `403 FORBIDDEN`（D15）。<br/>4. IP 與 User-Agent 存於獨立分表（`audit_client_info`）留存 180 天且屆期清除（D13）；審計表 `UPDATE` / `DELETE` / `TRUNCATE` 被 DB Trigger 阻擋；審計表與應用日誌完全不存在密碼、Token、MFA Secret 與完整 Cookie。 |

> **補充 NFR 驗收點**：跨 Realm Token 互打回 `403`；嘗試於 DB 直接對外部帳號寫入內部角色被複合外鍵拒絕；單次授權狀態查核 p95 < 5 ms；模擬 JWKS 不可用回 `503`；買家查詢他人資源回 `404`；暴力破解、大量停權／高頻角色異動、Keycloak 同步延遲（> 2m Warning / > 5m Critical）、審計寫入失敗與敏感欄位攔截告警於 Grafana 規則驗證可觸發。

---

### 6.2 跨團隊交棒清單（Handoff Checklist）

| 承接人／角色 | 交付目標 | 本文件對應重點與待展開項目 |
| :--- | :--- | :--- |
| **Henry**（SA / SD） | 系統架構設計、ERD 與 Sequence Diagrams | 1. 設計 `mercato_iam` ERD（`accounts`、`roles`、`permissions`、`role_permissions`、`account_roles`、`audit_logs`），明確標註 `(account_id, realm_type)` 與 `(role_id, realm_type)` 複合外鍵及 `scope_type` / `scope_id`。<br/>2. 繪製即時撤權查詢路徑、Keycloak 撤銷工作同交易寫入與背景持續重試（上限間隔 30 秒）、以及「最後一位 `SUPER_ADMIN`」併發加鎖防呆之 Sequence Diagram。<br/>3. 定義 `iam.api` 對 `ordering` / `catalog` 等模組的公開契約（含 P1 註銷檢核介面）。 |
| **Alex**（UI / UX） | UI Spec 與 3 處 Keycloak Theme（`docs/iam/ui-spec.md`） | **範圍對齊**：`docs/iam/ui-spec.md` 預先產出完整 UI 規格，**客製化前後台 SPA 畫面（含買家自助 MFA 與 P1 註銷流程）全面移至 P1**（與 `docs/mercato.md` 一致）。**P0 僅修改 3 處 Keycloak Theme**（買家與員工 Realm 共用）：<br/>1. 設定新密碼頁：移除勾選框，改為隱藏欄位固定送出 `logout-sessions=on`（D7）。<br/>2. 登入頁：固定顯示「連續輸入錯誤會暫時鎖定 15 分鐘」（D3）。<br/>3. 買家登入頁：固定顯示未完成註冊請使用「忘記密碼」重新收信完成驗證與設密（D21）。 |
| **Joe / Hank**（Backend） | OpenAPI Spec、Flyway Schema 與程式碼實作 | 1. 依據本文件與 Henry 的 SD（`docs/design/iam.md`）產出 `/api/v1/me/**`、`/api/v1/admin/iam/**` 之 OpenAPI 契約與 Flyway migration（`mercato_iam`）；**移除 `/api/v1/auth/**`**（登入、註冊、忘記密碼、改密、MFA 綁定皆由 Keycloak 託管頁承載，D11）。<br/>2. 實作資料驅動權限點攔截器、6 項保留權限約束、每次請求即時查核帳號狀態（p95 < 5 ms）與買家首次受保護 API 建立 `accounts`、Keycloak 撤銷工作同交易寫入與背景持續重試（上限間隔 30 秒，5 分鐘為告警門檻）、`reason` 5–500 字元驗證、IP／User-Agent 分表（`audit_client_info`）180 天清除、Append-Only Trigger 與敏感欄位 Sanitizer。<br/>3. 依 `docs/design/iam.md` 第八節分步過渡，從 `ADMIN`/`OPERATOR` 平滑演進至權限點與即時撤權（第 4 步正式啟用即時生效）。 |
| **Mary**（QA） | Test Plan 與 RTM（需求追蹤矩陣） | 1. 以 `IAM-FR-001` ～ `IAM-FR-009` 與 `IAM-NFR-001` ～ `IAM-NFR-005` 建立完整 RTM。<br/>2. 撰寫負向與安全測試案例：跨 Realm Token、DB 複合外鍵越權指派、先驗 Email 再設密（D21）、重寄驗證信僅受同帳號 60 秒冷卻（不回 429、不計入 IP 限流，D4）與入口 IP 合併表單 POST 限流回 429（D1）、不揭露鎖定狀態（D3）、停權後 0 秒阻擋（`403 ACCOUNT_NOT_ACTIVE`）與 Keycloak 撤銷工作同交易寫入／持續重試（上限間隔 30 秒）、自我提權（含改己持角色權限）`403 SELF_ROLE_CHANGE_FORBIDDEN` 優先於最後一位 `SUPER_ADMIN` `409`、6 項保留權限回 `409 RESERVED_PERMISSION`、併發降權／停用最後兩位 `SUPER_ADMIN`、`reason` 邊界（4/5/500/501 字元）、不存在帳號登入失敗不入 `audit_logs`（D12）、`OPS_ADMIN` 查審計回 `403`（D15）、審計表 `UPDATE`/`DELETE` 阻擋、日誌敏感字元掃描。 |
| **Dennis**（DevOps / SRE） | Keycloak IaC、Bootstrap、Runbook 與告警基線（`docs/iam/operations-baseline.md`） | 1. 配置本機／部署用 Keycloak 雙 Realm（`mercato-buyer` 開啟先驗 Email 再設密註冊、設定 `VERIFY_EMAIL` `emailResendCooldownSeconds = 60` 與 `actionTokenGeneratedByUserLifespan.verify-email=86400` 24h TTL，忘記密碼維持預設 5 分鐘；`mercato-staff` 關閉註冊並強制 TOTP MFA；兩者皆啟用 Brute Force 5 次鎖 15 分鐘）。<br/>2. 建置入口／閘道層 IP 限流（登入含 OTP／MFA、註冊、忘記密碼表單 POST 合併每 IP 20 次／5 分鐘回 `429`，排除頁面載入、靜態檔案、Token Refresh 與重寄驗證信連結，D1）、首位 `SUPER_ADMIN` 安全 Bootstrap 流程，以及員工遺失 MFA 重設（D20）與全體管理員鎖死復原手冊（D14）。<br/>3. 於 Grafana LGTM 建立 `IAM-NFR-005` 與 `docs/iam/operations-baseline.md` 定義之全部告警規則與演練腳本。 |
