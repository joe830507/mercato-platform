# ADR-0008：身分與授權邊界

- **狀態**：Accepted
- **日期**：2026-12-29
- **對應版本 / 階段**：`mercato` v1.5.1 / P0（P2 啟用賣家範圍）
- **相關文件**：
  - [IAM PRD & SRS](../iam/prd-srs.md)（`IAM-FR-001`、`005`、`006`，`IAM-NFR-001`、`003`）
  - [IAM 設計說明](../design/iam.md)（第二、四、七、八節）
  - [ADR-0001：Schema-per-Module 與邊界把關](ADR-0001-naming-schema-per-module-and-boundary-enforcement.md)
  - [ADR-0009：即時撤權與 Keycloak 最終同步](ADR-0009-immediate-revocation-and-keycloak-sync.md)

---

## 背景與問題（Context）

現有實作用兩個 Keycloak realm 區分買家與員工，授權則直接讀 Token 裡的 `ADMIN`、`OPERATOR`、`BUYER`，程式碼到處寫死角色名稱。PRD 要求：

1. 新增角色時不改 Schema，也不改授權程式。
2. 員工角色即使在程式有漏洞時，也不能被指派給買家。
3. 預留「只限某個店鋪」的授權範圍，日後還能加入倉庫等類型。

需要決定三件事：Keycloak 與我們的資料庫各管什麼、帳號用什麼識別碼、資料庫要擋到什麼程度。

---

## 決策（Decision）

1. **Keycloak 只負責證明「你是誰」**。登入、註冊、改密碼、MFA 都用它的託管頁面與 Authorization Code + PKCE，後端不接收密碼。P0 只小改 theme，自製 SPA 排在 P1。註冊採「先驗證 Email，再設定密碼」，避免別人先用受害者的 Email 設好密碼。角色、權限點與範圍以 `mercato_iam` 為唯一依據，Token 內的角色不再用來授權。
2. **維持兩個 realm**：`mercato-buyer` 與 `mercato-staff`。
3. **`account_id` 就是 Keycloak 的 `sub`**，不另造內部 ID。
4. **RBAC 存成資料**：程式只檢查權限點，不檢查角色名稱。
5. **由複合外鍵擋下錯誤指派**：`account_roles` 同時參照 `(account_id, realm_type)` 與 `(role_id, realm_type, scope_type)`。
6. **範圍用 `scope_type` + `scope_id`**，類型放在對照表。`SELLER` 的 `scope_id` 由 stored generated column 導出 `seller_id`，再對同 Schema 的 `sellers` 建外鍵。
7. **訪客、系統排程、Webhook 不建立帳號或角色**。
8. **保留權限只能屬於 `SUPER_ADMIN`**：`iam:role:manage`、`iam:account:create`、`iam:account:disable`、`iam:account:suspend`、`iam:account:unlock`、`payment:refund:manual_settle`。否則把 `iam:role:manage` 放進自訂角色，持有人就能指派 `SUPER_ADMIN`，違反 `IAM-FR-006`。API 以 `409 RESERVED_PERMISSION` 拒絕，資料庫再以旗標、複合外鍵與 CHECK 擋一次。

欄位與約束見[設計說明第四節](../design/iam.md#四資料模型)，已在 PostgreSQL 16.15 實測。

---

## 放棄的方案與取捨理由（Alternatives Considered & Rejected）

| 放棄方案 | 放棄理由 |
| :--- | :--- |
| **後端自己提供登入 API，再向 Keycloak 換 Token** | 密碼會經過我們的程式與日誌，也要自行處理 MFA、鎖定與必要動作；已拍板不自建登入系統。 |
| **單一 realm，用角色區分買家與員工** | 兩邊的註冊、MFA、Session 規則不同，設錯一處就可能讓買家取得後台 Token。 |
| **角色繼續放在 Token** | 撤權要等 Token 到期；每次調整權限都要改 Keycloak。 |
| **使用 Keycloak Authorization Services 管權限** | 店鋪、倉庫等業務範圍會散落在 Keycloak；每次授權都依賴它；資料庫也無法用外鍵保證正確。 |
| **另造內部 `account_id`，與 `sub` 對照** | 好處是換身分提供者時不用改業務資料。但每次請求要多一層對照，現有模組已使用 `sub`，現在改動成本大於效益。 |
| **只在程式檢查跨 realm 指派** | 手動修資料或程式漏洞都能繞過。 |
| **保留權限只在 API 檢查** | 手動修資料或日後新增的寫入路徑都能繞過；這是權限提升，值得多兩個欄位。 |
| **允許自訂角色持有 `iam:role:manage`，只禁止指派 `SUPER_ADMIN`** | 持有人仍可建立或指派其他高權限角色；規則要散落在每個寫入點。 |
| **用 trigger 檢查保留權限** | 約束即可做到，不必維護額外的程式。 |
| **範圍類型用列舉式 CHECK** | 每增加一種都要改表。 |
| **每種範圍各一個可空欄位（`seller_id`、`warehouse_id`…）** | 外鍵最直接，但新增類型就要改表與約束，與 PRD 的要求相反。 |

---

## 影響與約束（Consequences & Guardrails）

### 正向影響

- 新增角色只要加資料；新增範圍類型不需改表。
- 跨 realm 指派、範圍類型不符、不存在的賣家、把保留權限放進其他角色，在資料庫就會失敗。
- 業務模組只依賴 `iam.api`，不需要認識 Keycloak。

### 成本與約束

- **綁定 Keycloak 的 `sub`**：重建 realm、把使用者匯入新環境或更換身分提供者時，必須保留原本的 ID，否則購物車、訂單與審計都會對不上。備份與還原程序要包含 Keycloak 資料庫。
- **新的範圍類型沒有外鍵保護**：例如倉庫在別的 Schema，依 [ADR-0001](ADR-0001-naming-schema-per-module-and-boundary-enforcement.md) 不能建外鍵，只能由程式確認存在。
- **登入相關畫面受限於 Keycloak**：錯誤格式、重寄限流、鎖定與未驗證提示不完全照原 PRD，已決定接受，見[需求差異](../design/iam.md#十需求差異與決定)。
- **帳號管理無法下放**：客服或人資角色不能停權、開帳或解鎖，必須由 `SUPER_ADMIN` 操作。
- 權限點仍寫在程式裡，新增時必須同時加上 migration。

---

## 驗證方式與重新評估門檻（Verification & Revisit Triggers）

### 驗證方式

- 整合測試直接對資料庫寫入跨 realm、範圍不符、賣家不存在、重複指派，以及把保留權限放進其他角色（含填入假旗標），全部必須失敗。
- `arch-tests` 或靜態檢查確認過渡完成後不再有 `hasRole`。
- 跨 realm Token 互打回 `403`。

### 重新評估門檻

- 需要更換身分提供者，或同一個人要連結多個登入來源且 `sub` 不再固定：重新考慮內部帳號 ID。
- P2 開放賣家角色：同一權限點可能同時給員工與賣家，需要重新設計哪些權限可以指派給哪個 realm。
- 需要讓非 `SUPER_ADMIN` 停權或解鎖買家（例如 P2 的 `CUSTOMER_SUPPORT`）：逐一評估哪些權限可以取消保留，`iam:role:manage` 除外。
- 授權規則需要依資源屬性判斷（例如金額上限），RBAC 不足以表達時。
