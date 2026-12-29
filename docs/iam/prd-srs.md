# 模組一：會員與權限（IAM）PRD & SRS

> **文件用途**：作為 `mercato` 模組一「會員與權限（IAM）」的產品需求（PRD）與軟體需求規格（SRS）單一事實來源，供架構設計（SA/SD）、介面規格（UI）、後端實作（API/DB）、測試追蹤矩陣（RTM）與維運告警基線直接參照。
> **依據文件**：[`mercato.md`](../mercato.md) v1.5.1、[`ADR-0001`](../adr/ADR-0001-naming-schema-per-module-and-boundary-enforcement.md)
> **所屬模組**：`iam`（PostgreSQL Schema：`mercato_iam`；Keycloak Realms：`mercato-buyer`、`mercato-staff`）
> **版本與狀態**：v1.0（2026-12-29）— A / B / C 節需求定案
> **需求編號空間**：功能需求 `IAM-FR-001` ～ `IAM-FR-009`、非功能需求 `IAM-NFR-001` ～ `IAM-NFR-005`

---

## 一、文件資訊與需求編號總覽

### 1.1 專案階段與實作邊界

本規格依 `mercato` 階段路線圖明確區分 **P0 實作範圍** 與 **P1 / P2 預留規格**。P0 階段須將資料模型與安全邊界一次到位，使 P1 / P2 擴充時無須修改既有核心 Schema 或重構授權架構。

| 階段 | 定位 | 本模組（IAM）涵蓋範圍 |
| :--- | :--- | :--- |
| **P0（本階段實作）** | 核心交易與安全基線 | 雙 Realm 隔離（`mercato-buyer`、`mercato-staff`）、資料驅動 RBAC、訪客邊界、買家 Email 註冊與驗證、暴力破解鎖定、內部強制 MFA、密碼異動全裝置撤銷、單／全裝置登出、內部開帳與防呆、帳號停權／停用即時生效、不可竄改安全審計日誌 |
| **P1（規格預留、P1 實作）** | 買家體驗與法遵完善 | 匿名訪客購物車與登入後合併、買家主動註銷帳號（`IAM-FR-008`，P0 定規格、P1 實作）、買家第三方 OAuth 登入（如 Google / Apple） |
| **P2（架構預留、P2 啟用）** | 多賣家平台化與高安全治理 | 第三方賣家帳號（`Seller Owner`、`Seller Staff`）啟用、`SELLER` 店鋪範圍授權落地、平台細分角色（客服、財務／稽核、倉儲／物流）啟用、手機簡訊驗證（SMS OTP）、高風險操作雙人覆核（Maker-Checker）、後台 IP 白名單 |

### 1.2 需求編號索引（供 RTM 與 SA/SD 參照）

#### 功能需求（Functional Requirements）

| 需求編號 | 名稱 | P0 範圍 | P1 / P2 預留 |
| :--- | :--- | :--- | :--- |
| `IAM-FR-001` | 訪客邊界 | 僅可瀏覽與搜尋公開商品；加入購物車前須登入 | P1：匿名購物車與登入後合併 |
| `IAM-FR-002` | 買家註冊與 Email 驗證 | Email + 密碼註冊、驗證 Email 後方可登入、驗證信重寄限流 | P1/P2：第三方 OAuth 登入、手機簡訊驗證 |
| `IAM-FR-003` | 登入、暴力破解保護與 MFA | 同帳號／IP 連續錯誤 5 次鎖定 15 分鐘；內部強制 MFA、買家選配 | P1/P2：買家風險觸發式 MFA |
| `IAM-FR-004` | 密碼變更／重設與裝置登出 | 改密／重設後撤銷全裝置 Session；單裝置／全裝置登出 | — |
| `IAM-FR-005` | 內部人員開帳與生命週期 | 關閉公開註冊；`SUPER_ADMIN` 開帳指派角色；首登改密＋綁定 MFA；Bootstrap 首位 `SUPER_ADMIN` | P2：員工群組與批次入離職整合 |
| `IAM-FR-006` | 角色與權限管理防呆 | 限 `SUPER_ADMIN` 管理；禁停用／降權最後一位 `SUPER_ADMIN`；禁自我提權；高風險必填 `reason` | P2：雙人覆核（Maker-Checker）、後台 IP 白名單 |
| `IAM-FR-007` | 帳號停權與離職停用即時生效 | 同步撤銷 Keycloak Session 並透過每次請求查核 `mercato_iam` 狀態即時阻擋；買家進行中訂單不自動取消 | — |
| `IAM-FR-008` | 買家主動註銷 | **P0 僅定規格**（資料模型與邊界預留） | **P1 實作**：未完成訂單檢核、帳號停用＋PII 去識別化、保留歷史帳務 |
| `IAM-FR-009` | 安全審計日誌（Audit Log） | 必記認證、帳號、權限異動事件（含 `reason` 與前後狀態）；嚴禁記錄敏感憑證 | P2：外部 SIEM 匯出與長週期歸檔 |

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
| **3. 平台端** | 平台營運（Ops Admin） | `OPS_ADMIN` | `mercato-staff` | **P0 啟用** | 日常營運：管理 P0 單一自營賣家商品、庫存、出貨與訂單處理；不含 IAM 角色管理與高風險系統重送 |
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

- **需求描述**：外部買家可透過 Email 與密碼於 `mercato-buyer` 註冊帳號，並須完成 Email 所有權驗證後方可登入使用平台功能。
- **業務規則**：
  1. **註冊方式**：P0 僅支援 Email + 密碼（由 Keycloak `mercato-buyer` 承載認證與密碼雜湊）；Email 不分大小寫正規化且於 `mercato-buyer` 內唯一。
  2. **強制驗證後登入**：新註冊帳號在完成 Email 驗證前**禁止簽發正式登入 Session / Access Token**，登入嘗試須提示尚未完成 Email 驗證並提供重寄驗證信入口。
  3. **驗證信重寄限流**：驗證連結須具時效性（建議 24 小時內有效，單次使用）；重寄驗證信須實施頻率限制（例如同帳號每 60 秒最多 1 次、每小時上限 5 次，搭配 IP 限流），超過回傳 `429 RATE_LIMITED`。
  4. **帳號狀態同步**：買家完成首次註冊／驗證後，於 `mercato_iam` 建立對應之買家主檔與預設 `BUYER` 角色關聯。
  5. **P1 / P2 預留**：第三方 OAuth（Google / Apple 等）社交登入留 P1，手機號碼簡訊驗證（SMS OTP）留 P2。

### `IAM-FR-003`：登入、暴力破解保護與 MFA（P0 實作）

- **需求描述**：系統須防範密碼暴力破解攻擊，並針對內外部帳號套用分級多因素驗證（MFA）策略。
- **業務規則**：
  1. **暴力破解鎖定**：同一帳號或同一來源 IP 連續密碼輸入錯誤達 **5 次** 時，自動鎖定 **15 分鐘**（透過 Keycloak Brute Force Protection 控制帳號鎖定，並搭配邊緣／Redis IP 限流阻擋分散式帳密撞庫）。
  2. **鎖定計數重設**：登入成功或鎖定時間屆滿後，失敗計數自動歸零；鎖定期間即使輸入正確密碼亦拒絕登入，直到鎖定期結束或由 `SUPER_ADMIN` 依流程人工解鎖。
  3. **內部人員強制 MFA**：`mercato-staff` 所有帳號**強制啟用 MFA**（P0 採標準 TOTP Authenticator App），未完成 MFA 綁定者不可取得後台操作權限。
  4. **買家選配 MFA**：`mercato-buyer` 一般買家於 P0 不強制啟用 MFA，保留為選配設定（或留 P1 開放買家於會員中心自行開啟）。
  5. **Token 規格**：Access Token 預設有效時間為 **5 分鐘**，驗證時須檢核 `iss`、`aud` 與簽章，容許 30 秒時鐘誤差。

### `IAM-FR-004`：密碼變更／重設與裝置登出（P0 實作）

- **需求描述**：使用者變更密碼、透過忘記密碼重設密碼，或主動執行登出時，系統須確實撤銷對應的登入工作階段，避免憑證外洩後持續被濫用。
- **業務規則**：
  1. **改密／重設強制全裝置登出**：無論是「已登入狀態修改密碼」或「忘記密碼完成重設」，完成瞬間必須**強制撤銷該帳號所有既有 Keycloak Session 與 Refresh Token**，所有已登入裝置須重新認證。
  2. **登出目前裝置**：P0 提供單一裝置登出，僅撤銷當前裝置對應的 Session / Refresh Token，不影響其他裝置。
  3. **登出所有裝置**：P0 提供「登出所有裝置（Revoke All Sessions）」功能，一次撤銷該帳號於 Keycloak 的全部活躍 Session，並留下審計紀錄。
  4. **忘記密碼防列舉**：送出忘記密碼請求時，不論 Email 是否存在，API 皆回傳一致的成功訊息，避免洩漏註冊名單。

### `IAM-FR-005`：內部人員開帳與生命週期（P0 實作）

- **需求描述**：內部人員帳號屬於高權限資產，須由最高管理員集中控管開帳、角色指派與首次啟用流程。
- **業務規則**：
  1. **關閉公開註冊**：`mercato-staff` 嚴禁任何自助註冊端點或頁面。
  2. **集中開帳與指派**：內部人員帳號一律由 `SUPER_ADMIN` 建立，建立時同步指定所屬角色（如 `OPS_ADMIN`、`SUPER_ADMIN`）與授權範圍（`scope_type`）。
  3. **首次登入強制動作（Required Actions）**：新建立的內部帳號首次登入時，強制要求「設定新密碼（更新臨時密碼）」並「綁定 MFA（TOTP）」，兩項皆完成後方可進入後台系統。
  4. **首位 `SUPER_ADMIN` 初始化（Bootstrap）**：系統初次部署時，由受控的初始化流程（Bootstrap Script / 啟動期一次性 Seed，透過安全環境變數或一次性憑證）建立第一位 `SUPER_ADMIN`。該流程須具備**冪等性**，若系統已存在任何 `SUPER_ADMIN` 則自動略過，且首位管理員首次登入同樣須變更密碼與綁定 MFA。

### `IAM-FR-006`：角色與權限管理防呆（P0 實作；Maker-Checker 與 IP 白名單留 P2）

- **需求描述**：系統須對高風險的權限異動與管理員維護提供內建防呆規則，避免誤操作導致系統鎖死或內賊自我提權。
- **業務規則**：
  1. **唯一管理權限**：僅具備 IAM 角色管理權限之 `SUPER_ADMIN` 可建立／修改角色權限、指派／移除內部人員角色及管理帳號狀態。
  2. **禁止移除最後一位 `SUPER_ADMIN`**：系統在執行「停用帳號」或「移除／降級 `SUPER_ADMIN` 角色」前，須於同一資料庫交易內加鎖檢查：若目標帳號是目前系統中**最後一位處於啟用狀態（`ACTIVE`）的 `SUPER_ADMIN`**，一律拒絕操作並回傳明確業務衝突錯誤（`409`）。
  3. **禁止自我提權（No Self-Privilege Escalation）**：任何帳號（含 `SUPER_ADMIN`）皆禁止修改自己所屬的角色清單或替自己附加額外權限點。
  4. **高風險操作必填原因（`reason`）**：以下操作必須於請求中提供非空且經格式／長度檢核的操作原因 `reason`（否則回傳 `400 INVALID_REQUEST`），並強制寫入審計日誌：
     - 調整角色所含權限點
     - 指派或移除人員角色
     - 停用／啟用內部人員帳號
     - 停權／解封買家帳號
  5. **P2 擴充預留**：高風險權限異動與大量停權的「雙人覆核（Maker-Checker）」工作流，以及後台 `/api/v1/admin/**` 的「IP 白名單」限制，列為 P2 擴充項目。

### `IAM-FR-007`：帳號停權與離職停用即時生效（P0 實作）

- **需求描述**：當內部人員離職停用或買家因違規遭停權時，存取權限必須即時失效，不得等待 5 分鐘 Access Token 自然過期；同時需妥善界定買家進行中訂單的履約行為。
- **業務規則**：
  1. **雙軌即時撤權**：
     - 執行內部人員停用（`DISABLED`）或買家停權（`SUSPENDED`）時，交易提交後（或同步呼叫失敗時由可靠重試機制保證收斂）立即呼叫 Keycloak Admin API 撤銷該帳號全部活躍 Session／Refresh Token，並停用其 Keycloak 登入資格。
     - **每次受保護的 API 請求**（驗證 JWT 簽章與期限通過後），必須即時查核 `mercato_iam` 中該帳號的當前狀態（或透過具主動失效推播／即時查詢機制的狀態驗證）。一旦狀態非 `ACTIVE`（例如 `DISABLED`、`SUSPENDED`、`DELETED`），立即阻擋該請求並回傳 `403 FORBIDDEN`（或帳號停用專屬錯誤碼），**不等 5 分鐘 Access Token 到期**。
  2. **買家停權對訂單之業務規則**：
     - 買家帳號遭停權後，**立即禁止登入、加入購物車與建立新訂單**。
     - **已成立或已付款的進行中訂單不自動取消**：為維護交易完整性與避免非預期退款糾紛，既有進行中訂單維持原狀態照常履約，或由平台營運（`OPS_ADMIN`）依個案人工介入取消與退款。
  3. **解封／復用**：僅具權限的內部管理員可填寫 `reason` 執行解封／重新啟用，操作完整寫入審計日誌。

### `IAM-FR-008`：買家主動註銷（P0 定規格、P1 實作）

- **需求描述**：買家有權依法規（如個資保護與遺忘權）主動申請註銷帳號，但在保障交易完整性與財務稽核前提下，須滿足前置條件並採去識別化處理。
- **實作時程**：**P0 僅完成規格定義與資料狀態預留**（如帳號狀態枚舉預留 `DEACTIVATED` / `ANONYMIZED`），完整 API 與 UI 流程於 **P1 實作**。
- **業務規則**：
  1. **未完成訂單前置阻擋**：系統須先查詢 `ordering` 模組公開 API，確認該買家不存在任何「未完成訂單」（包含 `PENDING_PAYMENT`、`PAID`、`PREPARING`、`SHIPPED`、`DELIVERED` 鑑賞期內、`CANCELLING` 退款處理中）。若仍有任一未完成訂單，**禁止註銷**並回傳明確錯誤原因，提示買家待訂單完成或取消結案後再申請。
  2. **停用＋個人資料去識別化（Anonymization）**：符合條件並經買家二次確認（重新輸入密碼／驗證）後：
     - 撤銷該帳號全部 Keycloak Session 並刪除／停用 Keycloak 登入憑證。
     - 於 `mercato_iam` 將帳號標記為已註銷狀態，並將個人可識別資料（PII，如姓名、Email、電話、地址等）以不可逆之去識別化值覆寫（例如 `deleted_<accountId>@anonymized.local`），使原 Email 釋出或依合規政策控管。
  3. **歷史交易與帳務保留**：歷史訂單、付款、退款與安全審計紀錄**不得物理刪除**，僅以匿名化之 `customer_id` 關聯保留，確保財務對帳、稅務申報與稽核軌跡完整。

### `IAM-FR-009`：安全審計日誌（Audit Log）（P0 實作）

- **需求描述**：系統必須完整、不可竄改地記錄所有關鍵安全與權限異動事件，作為資安事件調查、法遵稽核與責任歸屬之依據。
- **必記事件清單**：
  1. **認證類**：登入成功、登入失敗（含暴力破解觸發鎖定）、登出目前裝置、登出所有裝置。
  2. **憑證與 MFA 類**：密碼變更、密碼重設、MFA 綁定／變更／重設。
  3. **帳號生命週期類**：內部人員帳號建立、內部帳號停用／啟用、買家帳號停權／解封、（P1）買家主動註銷。
  4. **角色與權限類**：角色建立／修改、角色權限點增刪、人員角色指派／移除。
  5. **後台受拒操作**：已認證使用者存取後台被拒（`403`、`404`、`409`）須以獨立交易（`REQUIRES_NEW`）記錄審計；未認證請求（`401`）則寫入結構化日誌與指標，避免遭惡意灌爆審計資料表。
- **必記欄位**：
  - 事件唯一識別碼（UUIDv7）、發生時間（UTC，由應用層 `Clock` 傳入）
  - 操作者資訊（`actor_id`、`actor_realm`、`actor_ip`、`user_agent`）
  - 動作類型（`action`）、結果（`SUCCESS` / `DENIED` / `FAILED`）
  - 目標對象（`target_type`、`target_id`）
  - 異動前後狀態快照（`before_state`、`after_state`，採 JSONB 白名單欄位）
  - 操作原因（`reason`，高風險操作必填）與關聯追蹤碼（`correlation_id`、`traceparent`）
- **嚴格敏感資料禁令**：
  - 審計日誌（包含 `before_state`、`after_state`、`reason` 與結構化應用日誌）**嚴禁寫入**任何明文或雜湊密碼、Access Token、Refresh Token、ID Token、Authorization Header、完整 Cookie、MFA Secret／Recovery Codes 或金流卡號。
  - 業務寫入成功時，審計紀錄須在同一交易提交（業務回滾則不留下「成功」紀錄）；若審計寫入失敗，業務不得靜默忽略，且須遞增 `mercato_audit_write_failed_total` 並觸發告警。

---

## 四、非功能需求（NFR）

### `IAM-NFR-001`：安全性與最小權限

1. **雙層隔離**：Keycloak 雙 Realm（`mercato-buyer` / `mercato-staff`）搭配 `mercato_iam` 複合外鍵，杜絕跨端憑證混用與越權指派。
2. **最小權限與預設拒絕**：所有非公開白名單 API 預設拒絕；後端僅檢查細粒度權限點（如 `order:ship`），且買家僅能存取屬於自己 `customer_id` 的資源。
3. **Token 與金鑰容錯**：嚴格驗證 JWT 簽章、`iss`、`aud` 與過期時間（容許 30 秒時鐘誤差）；若無法取得 Keycloak JWKS 金鑰驗證 Token，一律回傳 `503 SERVICE_UNAVAILABLE`，**絕不降級放行**。
4. **即時撤權效能**：請求層帳號狀態檢查須透過高效率索引（主鍵查詢或具即時失效機制的短期快取）執行，單次狀態查核 p95 延遲應低於 5 ms，確保即時阻擋不成為交易瓶頸。

### `IAM-NFR-002`：審計不可否認性與防洩漏

1. **不可竄改（Append-Only）**：`mercato_iam` 審計表須透過 PostgreSQL Trigger 強制阻擋任何應用程式層發起的 `UPDATE`、`DELETE` 與 `TRUNCATE` 操作（註：資料庫超級管理者層級防範屬 DBA / 雲端 KMS 與獨立日誌外送範疇）。
2. **零敏感資料外洩**：審計寫入元件須實作白名單序列化與關鍵字過濾守衛（Sanitizer），阻擋 `password`、`token`、`secret`、`cookie`、`authorization` 等欄位進入資料庫與日誌系統。
3. **防注入與長度控制**：對審計欄位中的 `sub`、`reason`、`user_agent` 等外部輸入執行控制字元過濾與長度上限裁切，防止 Log Injection。

### `IAM-NFR-003`：可擴充性

1. **Schema 免異動擴充角色**：新增角色（如 P2 的 `CUSTOMER_SUPPORT`、`FINANCE_AUDITOR`、`WAREHOUSE_STAFF`、`SELLER_OWNER`、`SELLER_STAFF`）僅需透過資料遷移或管理 API 新增角色與權限點對應資料，**不需變更資料庫 Schema 或重寫授權核心程式碼**。
2. **多維度範圍預留**：`scope_type`＋`scope_id` 模型於 P0 支援 `PLATFORM`，P2 直接啟用 `SELLER`（綁定 `seller_id`），並保留日後擴充多倉庫（`WAREHOUSE`）或區域營運範圍的彈性，符合 `ADR-0001` 模組邊界原則（不跨 Schema 建外鍵，僅保存邏輯 ID）。

### `IAM-NFR-004`：異常與邊界處理

1. **統一錯誤格式**：所有認證、授權與 IAM 管理 API 錯誤一律遵循 `mercato.md` 規範，回傳 RFC 9457 `application/problem+json`，包含 `code` 與 `correlationId`。
2. **防帳號列舉（Account Enumeration）**：登入失敗（帳號不存在或密碼錯誤）、忘記密碼請求皆回傳一致的通用錯誤／成功訊息，不向外部暴露特定 Email 是否已註冊。
3. **防水平越權資訊洩漏**：已登入買家嘗試讀取或操作不屬於自己的資源時，一律回傳 `404 NOT_FOUND`，不透露該資源是否存在。
4. **標準錯誤碼對應**：
   - 缺少必填欄位或 `reason` 格式不合：`400 INVALID_REQUEST`
   - 未登入或 Token 無效／過期：`401 UNAUTHENTICATED`
   - 跨 Realm Token、權限點不足或帳號已停權／停用：`403 FORBIDDEN`
   - 資源不存在或跨人存取：`404 NOT_FOUND`
   - 違反業務防呆（如停用最後一位 `SUPER_ADMIN`、自我提權、有未完成訂單申請註銷）：`409` 搭配專屬業務錯誤碼
   - 觸發重寄限流或暴力破解 IP 限流：`429 RATE_LIMITED`
   - JWKS 金鑰不可用：`503 SERVICE_UNAVAILABLE`

### `IAM-NFR-005`：可觀測性與告警需求（對接 DevOps）

所有 IAM 關鍵指標與結構化日誌須接入 OpenTelemetry 與 Grafana LGTM（Prometheus / Loki / Tempo），並由 DevOps 建立以下 P0 基線告警規則：

| 告警類別 | 監控訊號／指標建議 | 觸發條件（基線建議，可依環境調校） | 嚴重度 |
| :--- | :--- | :--- | :--- |
| **連續暴力破解／鎖定激增** | `mercato_iam_login_failed_total`、`mercato_iam_account_locked_total` | 5 分鐘內單一 IP 登入失敗 ≥ 20 次，或全系統帳號鎖定 ≥ 5 次 | Warning / Critical |
| **異常大量停權／權限異動** | `mercato_iam_account_status_changed_total`、`mercato_iam_role_changed_total` | 10 分鐘內停權／停用帳號 ≥ 10 筆，或出現非預期高頻權限異動 | Critical |
| **審計寫入失敗** | `mercato_audit_write_failed_total` ＋ `ERROR` 日誌 | 5 分鐘內增量 > 0（任何一筆即告警） | Critical |
| **敏感資料寫入攔截** | `mercato_iam_sensitive_field_blocked_total` ＋ `WARN/ERROR` 日誌 | 偵測到有程式嘗試將敏感鍵名寫入 Audit Log（增量 > 0 即告警） | Critical |
| **JWKS 驗證不可用** | `mercato_iam_jwks_unavailable_total` | 1 分鐘內增量 > 0 | Critical |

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

### 5.2 Activity 圖 1：買家註冊、Email 驗證、登入與連續失敗鎖定流程

對應 `IAM-FR-002`、`IAM-FR-003`、`IAM-FR-009` 與 `IAM-NFR-004`：

```mermaid
flowchart TD
    START(["開始：訪客進入註冊或登入"]) --> CHOOSE{"選擇動作"}

    %% 註冊與驗證分支
    CHOOSE -- "註冊新帳號" --> REG_SUBMIT["提交 Email 與密碼<br/>(mercato-buyer)"]
    REG_SUBMIT --> REG_VALID{"Email 格式、密碼規則<br/>與唯一性檢查通過？"}
    REG_VALID -- "否" --> REG_ERR["回傳 400 / 409 錯誤<br/>(不洩漏敏感資訊)"]
    REG_ERR --> END_FAIL(["結束"])

    REG_VALID -- "是" --> CREATE_KC["Keycloak 建立未驗證帳號<br/>並寄送 Email 驗證信"]
    CREATE_KC --> WAIT_VERIFY{"買家點擊驗證連結？"}
    WAIT_VERIFY -- "逾時或未收到：請求重寄" --> RESEND_RL{"重寄限流檢查<br/>(帳號/IP) 通過？"}
    RESEND_RL -- "超限" --> ERR_429["回傳 429 RATE_LIMITED"]
    ERR_429 --> WAIT_VERIFY
    RESEND_RL -- "通過" --> RESEND_MAIL["重新寄送驗證信"]
    RESEND_MAIL --> WAIT_VERIFY

    WAIT_VERIFY -- "連結有效且完成驗證" --> MARK_VERIFIED["標記 Email 已驗證<br/>同步建立 mercato_iam 買家主檔"]
    MARK_VERIFIED --> LOGIN_START

    %% 登入與暴力破解分支
    CHOOSE -- "登入" --> LOGIN_START["提交 Email 與密碼"]
    LOGIN_START --> IP_RL{"IP 層限流通過？"}
    IP_RL -- "否" --> ERR_IP_429["回傳 429 RATE_LIMITED<br/>寫入結構化日誌與指標"]
    ERR_IP_429 --> END_FAIL

    IP_RL -- "是" --> LOCK_CHK{"帳號目前是否處於<br/>15 分鐘鎖定期？"}
    LOCK_CHK -- "是" --> AUDIT_LOCKED["寫入登入失敗審計日誌<br/>與暴力破解指標"]
    AUDIT_LOCKED --> ERR_LOCKED["拒絕登入：帳號暫時鎖定<br/>(統一錯誤語意)"]
    ERR_LOCKED --> END_FAIL

    LOCK_CHK -- "否" --> VERIFY_CRED{"密碼正確？"}
    VERIFY_CRED -- "否" --> INC_FAIL["失敗計數 + 1"]
    INC_FAIL --> REACH_5{"連續失敗達 5 次？"}
    REACH_5 -- "是" --> LOCK_15["鎖定帳號 15 分鐘<br/>(Keycloak Brute Force)<br/>觸發鎖定指標與審計日誌"]
    LOCK_15 --> ERR_LOCKED
    REACH_5 -- "否" --> AUDIT_FAIL["寫入登入失敗審計日誌<br/>回傳 401 統一錯誤訊息"]
    AUDIT_FAIL --> END_FAIL

    VERIFY_CRED -- "是" --> EMAIL_CHK{"Email 已完成驗證？"}
    EMAIL_CHK -- "否" --> ERR_UNVERIFIED["拒絕簽發 Token<br/>提示須先完成 Email 驗證"]
    ERR_UNVERIFIED --> END_FAIL

    EMAIL_CHK -- "是" --> STATUS_CHK{"mercato_iam 帳號狀態<br/>是否為 ACTIVE？"}
    STATUS_CHK -- "否 (停權/註銷)" --> AUDIT_DENY["寫入登入被拒審計日誌<br/>回傳 403 FORBIDDEN"]
    AUDIT_DENY --> END_FAIL

    STATUS_CHK -- "是" --> ISSUE_TOKEN["重設失敗計數為 0<br/>簽發 Access Token (5m) 與 Refresh Token<br/>寫入登入成功審計日誌"]
    ISSUE_TOKEN --> END_OK(["結束：登入成功"])
```

### 5.3 Activity 圖 2：內部人員停用／買家停權的即時阻擋與審計留痕流程

對應 `IAM-FR-006`、`IAM-FR-007`、`IAM-FR-009`、`IAM-NFR-002`：

```mermaid
flowchart TD
    START(["開始：管理員發起停用內部帳號或停權買家"]) --> AUTH_CHK{"已認證且具備對應權限點<br/>(iam:account:suspend / disable)？"}
    AUTH_CHK -- "否" --> AUDIT_403["獨立交易寫入拒絕審計日誌<br/>回傳 403 FORBIDDEN"]
    AUDIT_403 --> END_STOP(["結束"])

    AUTH_CHK -- "是" --> REASON_CHK{"請求包含有效操作原因 reason？"}
    REASON_CHK -- "否" --> ERR_400["回傳 400 INVALID_REQUEST"]
    ERR_400 --> END_STOP

    REASON_CHK -- "是" --> TARGET_TYPE{"目標帳號類型？"}
    TARGET_TYPE -- "內部人員 (mercato-staff)" --> GUARD_LAST{"是否為最後一位 ACTIVE<br/>的 SUPER_ADMIN？"}
    GUARD_LAST -- "是" --> AUDIT_409["獨立交易寫入拒絕審計日誌<br/>回傳 409 LAST_SUPER_ADMIN"]
    AUDIT_409 --> END_STOP
    GUARD_LAST -- "否" --> TX_BEGIN

    TARGET_TYPE -- "買家 (mercato-buyer)" --> TX_BEGIN["開啟資料庫交易：<br/>鎖定目標帳號並讀取 before_state"]

    TX_BEGIN --> UPDATE_STATUS["更新 mercato_iam 帳號狀態為<br/>DISABLED (員工) 或 SUSPENDED (買家)"]
    UPDATE_STATUS --> WRITE_AUDIT["同一交易寫入安全審計日誌<br/>(actor, target, before/after, reason, correlationId)<br/>(嚴禁寫入密碼/Token/Cookie)"]
    WRITE_AUDIT --> AUDIT_OK{"審計寫入成功？"}
    AUDIT_OK -- "否" --> ROLLBACK["回滾整筆交易<br/>遞增 mercato_audit_write_failed_total 並告警<br/>回傳 500 INTERNAL_ERROR"]
    ROLLBACK --> END_STOP

    AUDIT_OK -- "是" --> TX_COMMIT["提交資料庫交易"]
    TX_COMMIT --> REVOKE_KC["同步呼叫 Keycloak Admin API：<br/>停用帳號並撤銷全部既有 Session / Refresh Token"]
    REVOKE_KC --> KC_OK{"Keycloak 撤銷成功？"}
    KC_OK -- "否" --> RETRY_ALERT["寫入 ERROR 日誌與補償重試佇列<br/>(mercato_iam 已為停用狀態，請求仍會被即時阻擋)"]
    KC_OK -- "是" --> ORDER_NOTE["買家停權不自動取消進行中訂單<br/>(由原流程履約或營運人工介入)"]
    RETRY_ALERT --> ORDER_NOTE

    ORDER_NOTE --> NEXT_REQ["後續請求攜帶尚未過期之 5 分鐘 Access Token 進站"]
    NEXT_REQ --> JWT_OK["驗證 JWT 簽章 / iss / aud 通過"]
    JWT_OK --> IAM_LOOKUP["即時查核 mercato_iam 帳號狀態"]
    IAM_LOOKUP --> BLOCK_NOW["狀態非 ACTIVE：立即阻擋並回傳 403 FORBIDDEN<br/>(不等 Access Token 到期)"]
    BLOCK_NOW --> END_DONE(["結束：即時阻擋與審計完成"])
```

---

## 六、驗收標準與交棒清單

### 6.1 功能驗收標準（對應 `IAM-FR-001` ～ `IAM-FR-009`）

| 需求編號 | 驗收標準（Acceptance Criteria） |
| :--- | :--- |
| `IAM-FR-001` | 1. 訪客呼叫 `GET /api/v1/products/**`、`GET /api/v1/search/**` 成功回傳公開資料。<br/>2. 訪客呼叫 `POST /api/v1/cart/items`、`GET /api/v1/cart`、`POST /api/v1/checkouts` 皆回傳 `401 UNAUTHENTICATED`。<br/>3. 未明確列入公開白名單的任何新端點預設回傳 `401`（預設拒絕）。 |
| `IAM-FR-002` | 1. 買家於 `mercato-buyer` 完成註冊後，未點選驗證信前嘗試登入被拒。<br/>2. 重寄驗證信超過限流門檻回傳 `429 RATE_LIMITED`。<br/>3. 完成 Email 驗證後可成功登入，且 `mercato_iam` 建立對應買家帳號與 `BUYER` 角色。 |
| `IAM-FR-003` | 1. 同一帳號連續密碼錯誤 5 次後，第 6 次（即使密碼正確）在 15 分鐘內被鎖定拒絕。<br/>2. 同一 IP 連續暴力破解觸發限流回傳 `429`。<br/>3. 內部人員（`mercato-staff`）未綁定 MFA 無法取得正式後台 Access Token；一般買家不強制 MFA 即可登入。 |
| `IAM-FR-004` | 1. 帳號於裝置 A 與 B 同時登入；於裝置 A 執行「登出目前裝置」後，A 失效、B 仍有效。<br/>2. 執行「登出所有裝置」或「變更／重設密碼」後，裝置 A 與 B 的 Refresh Token / Session 均立即失效。<br/>3. 忘記密碼輸入存在與不存在的 Email，回傳完全一致的回應狀態與訊息。 |
| `IAM-FR-005` | 1. `mercato-staff` 無法進行公開自助註冊。<br/>2. `SUPER_ADMIN` 建立內部帳號並指派 `OPS_ADMIN` 後，該員工首次登入強制要求修改密碼與綁定 MFA。<br/>3. 空資料庫啟動 Bootstrap 建立第一位 `SUPER_ADMIN`；重複執行 Bootstrap 不建立重複帳號也不覆蓋既有密碼。 |
| `IAM-FR-006` | 1. `OPS_ADMIN` 呼叫角色或權限管理 API 回傳 `403 FORBIDDEN`。<br/>2. 嘗試停用或降權系統中最後一位 `ACTIVE` 的 `SUPER_ADMIN` 回傳 `409` 且狀態不變。<br/>3. `SUPER_ADMIN` 嘗試修改自身角色／提權被拒（`409` / `403`）。<br/>4. 執行角色異動或停用／停權帳號時省略 `reason` 或傳空白字串，回傳 `400 INVALID_REQUEST`。 |
| `IAM-FR-007` | 1. 內部人員離職停用或買家停權後，即使持 1 秒前簽發且尚餘近 5 分鐘效期的 Access Token 呼叫 API，仍**立即**回傳 `403 FORBIDDEN`。<br/>2. Keycloak 端對應 Session 已同步撤銷，無法再以 Refresh Token 換發新 Token。<br/>3. 買家停權前已成立／已付款的進行中訂單維持原狀態，不會被自動取消；停權後發起新下單被拒。 |
| `IAM-FR-008` | **（P0 驗收規格與狀態預留；P1 驗收實作）**<br/>1. P0：DB 狀態模型與跨模組查詢契約已預留註銷狀態與未完成訂單檢核介面。<br/>2. P1：存在任一未完成訂單時申請註銷回傳 `409`；無未完成訂單時成功註銷，PII 欄位不可逆去識別化，歷史訂單與帳務紀錄完整保留且原帳號無法再登入。 |
| `IAM-FR-009` | 1. 登入成功／失敗、登出、改密／重設、MFA 異動、開帳／停用、角色權限異動、停權／解封皆產生對應審計紀錄，含 `actor`、`target`、`before`/`after`、`reason`、`correlationId`。<br/>2. 已登入者後台被拒（`403`/`404`/`409`）以獨立交易寫入審計；業務回滾時不留成功審計。<br/>3. 對審計表執行 `UPDATE` / `DELETE` / `TRUNCATE` 被 DB Trigger 阻擋。<br/>4. 驗證審計表與應用日誌中完全不存在密碼、Token、MFA Secret 與完整 Cookie。 |

> **補充 NFR 驗收點**：跨 Realm Token 互打回 `403`；嘗試於 DB 直接對外部帳號寫入內部角色被複合外鍵拒絕；模擬 JWKS 不可用回 `503`；買家查詢他人資源回 `404`；審計寫入失敗與暴力破解告警於 Grafana 規則驗證可觸發。

---

### 6.2 跨團隊交棒清單（Handoff Checklist）

| 承接人／角色 | 交付目標 | 本文件對應重點與待展開項目 |
| :--- | :--- | :--- |
| **Henry**（SA / SD） | 系統架構設計、ERD 與 Sequence Diagrams | 1. 設計 `mercato_iam` ERD（`accounts`、`roles`、`permissions`、`role_permissions`、`account_roles`、`audit_logs`），明確標註 `(account_id, realm_type)` 與 `(role_id, realm_type)` 複合外鍵及 `scope_type` / `scope_id`。<br/>2. 繪製即時撤權查詢路徑、Keycloak Admin API 同步撤銷失敗補償、以及「最後一位 `SUPER_ADMIN`」併發加鎖防呆之 Sequence Diagram。<br/>3. 定義 `iam.api` 對 `ordering` / `catalog` 等模組的公開契約（含 P1 註銷檢核介面）。 |
| **Alex**（UI / UX） | UI Spec 與 Wireframe | 1. **前台**：買家註冊、Email 驗證提示與重寄倒數（含 429 提示）、登入與鎖定提示、忘記密碼（防列舉統一提示）、帳號安全頁（修改密碼、登出目前／所有裝置）、P1 註銷入口與未完成訂單阻擋彈窗。<br/>2. **後台**：`mercato-staff` 登入與首次登入改密＋MFA 綁定引導頁、內部人員開帳／停用表單（必填 `reason`）、角色權限矩陣編輯頁（防呆提示）、買家停權／解封對話框（必填 `reason` 與進行中訂單提示）。 |
| **Joe / Hank**（Backend） | OpenAPI Spec、Flyway Schema 與程式碼實作 | 1. 依據本文件與 Henry 的 SD 產出 `/api/v1/auth/**`、`/api/v1/me/**`、`/api/v1/admin/iam/**` 之 OpenAPI 契約與 Flyway migration（`mercato_iam`）。<br/>2. 實作資料驅動權限點攔截器、每次請求即時查核帳號狀態機制、Append-Only Audit Trigger 與敏感欄位 Sanitizer。<br/>3. 對齊並升級 P0a 第 4 項既有實作（從 `ADMIN`/`OPERATOR` 平滑演進至權限點與即時撤權）。 |
| **Mary**（QA） | Test Plan 與 RTM（需求追蹤矩陣） | 1. 以 `IAM-FR-001` ～ `IAM-FR-009` 與 `IAM-NFR-001` ～ `IAM-NFR-005` 建立完整 RTM。<br/>2. 撰寫負向與安全測試案例：跨 Realm Token、DB 複合外鍵越權指派、暴力破解 5 次鎖 15 分鐘、停權後舊 5 分鐘 Token 即時回 `403`、併發刪除最後兩位 `SUPER_ADMIN`、自我提權、缺少 `reason`、審計表 `UPDATE`/`DELETE` 阻擋、日誌敏感字元掃描。 |
| **Dennis**（DevOps / SRE） | Keycloak IaC、Bootstrap 與告警基線 | 1. 配置本機／部署用 Keycloak 雙 Realm（`mercato-buyer` 開啟註冊與 Email 驗證、`mercato-staff` 關閉註冊並強制 TOTP MFA；兩者皆啟用 Brute Force 5 次鎖 15 分鐘）。<br/>2. 規劃首位 `SUPER_ADMIN` 安全 Bootstrap 流程與密鑰管理。<br/>3. 於 Grafana LGTM 建立 `IAM-NFR-005` 定義之暴力破解、異常停權、審計失敗、敏感欄位攔截與 JWKS 不可用告警規則。 |
