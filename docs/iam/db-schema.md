# IAM 細部資料庫設計與 ERD

> **狀態**：已通過審查。Tech Lead 已對第一版提出裁定，本版已依裁定修改並通過複審。
> **依據**：[IAM 系統設計](../design/iam.md)（以下簡稱「設計」）、[ADR-0008](../adr/ADR-0008-identity-and-authorization-boundary.md)、[ADR-0009](../adr/ADR-0009-immediate-revocation-and-keycloak-sync.md)、[ADR-0010](../adr/ADR-0010-login-event-auditing.md)、[IAM PRD & SRS](prd-srs.md)、[`mercato.md`](../mercato.md)。內容不一致時以設計與 ADR 為準，裁定紀錄見[第七節](#七審查裁定)。
> **範圍**：PostgreSQL 18.7 的 `mercato_iam` Schema。本文不是 migration，欄位與約束由後續的 V3 起實作。
> **版本更新**：本機 Compose 與 Testcontainers 已升級至 PostgreSQL 18.7。下列 16.15 實測紀錄保留原測試版本。

## 一、閱讀方式

### 1.1 標記

| 標記 | 意思 |
| ----- | ----- |
| **現況** | [V1](../../mercato-core/modules/iam/src/main/resources/db/migration/iam/V1__init_schema.sql)、[V2](../../mercato-core/modules/iam/src/main/resources/db/migration/iam/V2__create_iam_tables.sql) 已建立，不改 |
| **新增** | 設計已定，V3 起建立 |
| **變更** | 既有資料表要調整的部分 |

### 1.2 資料表總覽

| 資料表 | 狀態 | 用途 | 會不會刪除資料 |
| ----- | ----- | ----- | ----- |
| [`accounts`](#31-accounts新增) | 新增 | 帳號狀態，取代 `users_profile` | 不刪 |
| [`sellers`](#32-sellers現況不變) | 現況 | 賣家主檔 | 不刪 |
| [`scope_types`](#33-scope_types新增) | 新增 | 授權範圍的類型 | 不刪 |
| [`roles`](#34-roles新增) | 新增 | 角色 | P0 沒有刪除 API |
| [`permissions`](#35-permissions新增) | 新增 | 權限點，只由 migration 維護 | 只由 migration |
| [`role_permissions`](#36-role_permissions新增) | 新增 | 角色包含的權限點 | 修改角色權限時整組取代 |
| [`account_roles`](#37-account_roles新增) | 新增 | 角色指派 | 移除指派時刪除該列，紀錄留在審計 |
| [`keycloak_sync_tasks`](#38-keycloak_sync_tasks新增) | 新增 | Keycloak 撤銷與同步工作 | 不刪，每個帳號最多一列 |
| [`keycloak_event_cursors`](#39-keycloak_event_cursors新增) | 新增 | 登入事件的拉取進度 | 不刪，固定四列 |
| [`audit_logs`](#310-audit_logs變更) | 變更 | 審計主體，只能新增 | 永不刪改 |
| [`audit_client_info`](#311-audit_client_info新增) | 新增 | 審計的 IP 與 User-Agent | 180 天後清除 |
| [`users_profile`](#312-users_profile現況之後移除) | 現況 | 沒有程式使用，之後移除 | 見[第六節](#六由現況演進) |

指派表一律叫 `account_roles`，與設計相同。它就是其他討論中的 `role_assignments`，以及 PRD 2.2 舉例的 `user_roles`、`account_role_assignments`，不另建一張表。

### 1.3 共同規則

* **時間**：一律 `TIMESTAMPTZ`，沒有預設值，由應用層的 `Clock` 傳入 UTC（沿用 V2）。唯一的例外是清除過期 IP：trigger 與清除 SQL 都用資料庫時間，見 [3.11](#311-audit_client_info新增)。
* **識別碼**：`account_id` 就是 Keycloak 的 `sub`，不另造內部 ID。`audit_id` 沿用現有的 UUIDv7；其他 UUID 也由應用層或 migration 產生，資料庫不設預設值。
* **外鍵**：只在 `mercato_iam` 內建立，不設 `ON DELETE CASCADE` 與 `ON UPDATE CASCADE`。其他模組只存 `account_id`，不跨 Schema 建外鍵。
* **命名**：沿用現有慣例 `pk_`、`fk_`、`uq_`、`chk_`、`idx_`。本文列出的名稱是建議值。
* **版本**：`accounts.version` 與 `roles.version` 都從 1 開始（沿用 `catalog` 的慣例）。
* **`NULL` 與 CHECK**：CHECK 遇到 `NULL` 會視為通過，複合外鍵只要有一欄是 `NULL` 也不檢查。因此參與隔離的欄位（`realm_type`、`scope_type`、兩個保留旗標）全部必須是 `NOT NULL`。

## 二、ERD

```mermaid
erDiagram
    accounts ||--o{ account_roles : "被指派"
    roles ||--o{ account_roles : "指派給"
    sellers |o--o{ account_roles : "SELLER 範圍"
    scope_types ||--o{ roles : "限定範圍"
    roles ||--o{ role_permissions : "包含"
    permissions ||--o{ role_permissions : "屬於"
    accounts ||--o| keycloak_sync_tasks : "待同步"
    audit_logs ||--o| audit_client_info : "IP 與 UA"

    accounts {
        varchar_128 account_id PK "Keycloak sub"
        varchar_16 realm_type "BUYER 或 STAFF"
        varchar_24 status
        varchar_128 display_name "可空"
        varchar_256 email "可空，不唯一"
        timestamptz anonymized_at "可空，限 DEACTIVATED"
        bigint version
        timestamptz created_at
        timestamptz updated_at
    }
    sellers {
        varchar_64 seller_id PK "現況"
        varchar_128 name
        varchar_24 type
        varchar_24 status
        timestamptz created_at
        timestamptz updated_at
    }
    scope_types {
        varchar_32 scope_type PK
        varchar_256 description
    }
    roles {
        uuid role_id PK
        varchar_64 role_code UK
        varchar_16 realm_type
        varchar_32 scope_type FK
        varchar_128 display_name
        boolean is_system
        boolean allows_reserved
        bigint version
        timestamptz created_at
        timestamptz updated_at
    }
    permissions {
        varchar_128 permission_code PK
        boolean is_reserved
        varchar_256 description
        timestamptz created_at
    }
    role_permissions {
        uuid role_id PK, FK
        varchar_128 permission_code PK, FK
        boolean allows_reserved FK
        boolean is_reserved FK
        timestamptz created_at
    }
    account_roles {
        uuid assignment_id PK
        varchar_128 account_id FK
        varchar_16 realm_type FK
        uuid role_id FK
        varchar_32 scope_type FK
        varchar_64 scope_id "PLATFORM 時為空"
        varchar_64 seller_id FK "由資料庫導出"
        varchar_128 granted_by
        timestamptz created_at
    }
    keycloak_sync_tasks {
        varchar_128 account_id PK, FK
        bigint requested_version
        bigint synced_version
        boolean logout_requested
        boolean unlock_requested
        boolean setup_email_requested
        integer attempt_count
        timestamptz next_attempt_at
        timestamptz pending_since "可空，已同步時為空"
        varchar_64 lease_owner "可空"
        timestamptz lease_until "可空"
        varchar_512 last_error "可空"
        timestamptz updated_at
    }
    keycloak_event_cursors {
        varchar_16 realm_type PK
        varchar_16 stream PK "USER 或 ADMIN"
        timestamptz pulled_until "可空"
        timestamptz last_success_at "可空"
        varchar_64 lease_owner "可空"
        timestamptz lease_until "可空"
    }
    audit_logs {
        uuid audit_id PK
        varchar_128 actor_id
        varchar_64 actor_role
        varchar_64 actor_realm
        varchar_128 action
        varchar_64 resource_type
        varchar_128 resource_id
        varchar_16 outcome
        jsonb before_state "可空"
        jsonb after_state "可空"
        varchar_512 reason "可空"
        jsonb metadata "可空"
        varchar_128 correlation_id
        varchar_64 trace_id "可空"
        timestamptz created_at
        varchar_16 source "新增"
        varchar_64 source_event_key "新增，可空"
        timestamptz occurred_at "新增，可空"
    }
    audit_client_info {
        uuid audit_id PK, FK
        varchar_45 ip_address "可空"
        varchar_512 user_agent "可空"
        timestamptz purge_after
    }
```

* `varchar_128` 代表 `VARCHAR(128)`，其餘類推。圖中省略即將移除的 `users_profile`。
* Mermaid 無法表示複合外鍵。`account_roles` 標 `FK` 的欄位組合見 [3.7](#37-account_roles新增)，`role_permissions` 見 [3.6](#36-role_permissions新增)。
* `audit_logs` 與 `accounts` **刻意不建外鍵**：審計會記錄沒有 `accounts` 列的買家、`SYSTEM` 與其他類型的對象。`granted_by` 可能是 `SYSTEM`，同樣不建外鍵。

## 三、資料表

### 3.1 `accounts`（新增）

| 欄位 | 型別 | `NOT NULL` | 說明 |
| ----- | ----- | :-----: | ----- |
| `account_id` | `VARCHAR(128)` | ✓ | Keycloak `sub` |
| `realm_type` | `VARCHAR(16)` | ✓ | `BUYER`、`STAFF`；建立後不變 |
| `status` | `VARCHAR(24)` | ✓ | 見下方約束 |
| `display_name` | `VARCHAR(128)` | | 顯示用快照。買家註冊時沒有姓名 |
| `email` | `VARCHAR(256)` | | 顯示用快照，可能過期，不可用來識別帳號 |
| `anonymized_at` | `TIMESTAMPTZ` | | 完成去識別化的時間 |
| `version` | `BIGINT` | ✓ | 從 1 開始，狀態每次真的改變才加 1 |
| `created_at`、`updated_at` | `TIMESTAMPTZ` | ✓ | |

| 約束 | 內容 | 擋下什麼 |
| ----- | ----- | ----- |
| `pk_accounts` | `(account_id)` | 重複建檔、同時開帳 |
| `uq_accounts_id_realm` | `UNIQUE (account_id, realm_type)` | 供 `account_roles` 的複合外鍵參照 |
| `chk_accounts_realm_type` | `realm_type IN ('BUYER', 'STAFF')` | 未知的 realm |
| `chk_accounts_status_realm` | `status = 'ACTIVE'`，或 `BUYER` 搭配 `SUSPENDED`、`DEACTIVATED`，或 `STAFF` 搭配 `DISABLED` | 員工被停權、買家被停用，以及 `DELETED` 等未定義的狀態 |
| `chk_accounts_anonymized_at` | `anonymized_at IS NULL OR status = 'DEACTIVATED'` | 不是 `DEACTIVATED` 卻填了 `anonymized_at` |
| `chk_accounts_version` | `version >= 1` | 從 1 開始 |

| 索引 | 服務的查詢 |
| ----- | ----- |
| `pk_accounts` | 每次請求授權（[4.1](#41-每次請求授權)）、鎖定帳號列 |
| `idx_accounts_list (realm_type, status, created_at DESC, account_id DESC)` | 後台帳號清單，同時指定 `realmType` 與 `status`（見 [4.2](#42-查詢與索引對照)） |
| `idx_accounts_realm_created (realm_type, created_at DESC, account_id DESC)` | 後台帳號清單，只指定 `realmType` |
| `idx_accounts_email_lower (lower(email))` | 後台依 Email **完整比對**，條件必須寫成 `lower(email) = lower(:email)`；不支援部分比對 |

* 帳號清單的 `realmType` 必填，依 `created_at DESC, account_id DESC` 排序。`status` 選填，兩個索引分別對應有填與沒填，都不必另外排序。
* CHECK 只看得到最後的值，看不到前後狀態。`SUSPENDED` 直接轉 `DEACTIVATED`、或從 `DEACTIVATED` 轉回 `ACTIVE`，要由程式在鎖定帳號列後檢查，不符就回 `409 INVALID_STATUS_TRANSITION`。
* `anonymized_at` 為空的 `DEACTIVATED` 是合法狀態，代表去識別化尚未完成。P1 註銷時先轉 `DEACTIVATED`，再把 `email` 與 `display_name` 清成空值並填 `anonymized_at`，不使用含帳號 ID 的假 Email。
* `email` 不設唯一。唯一性由 Keycloak 保證。

### 3.2 `sellers`（現況，不變）

| 欄位 | 型別 | `NOT NULL` | 說明 |
| ----- | ----- | :-----: | ----- |
| `seller_id` | `VARCHAR(64)` | ✓ | 主鍵 `pk_sellers` |
| `name` | `VARCHAR(128)` | ✓ | |
| `type` | `VARCHAR(24)` | ✓ | `chk_sellers_type`：`SELF_OPERATED`、`THIRD_PARTY` |
| `status` | `VARCHAR(24)` | ✓ | `chk_sellers_status`：`ACTIVE`、`SUSPENDED` |
| `created_at`、`updated_at` | `TIMESTAMPTZ` | ✓ | |

* 現有種子 `sel_self_operated` 保留。唯一的變化是開始被 `account_roles.seller_id` 參照。
* 主鍵索引已足夠，不新增索引。

### 3.3 `scope_types`（新增）

| 欄位 | 型別 | `NOT NULL` | 說明 |
| ----- | ----- | :-----: | ----- |
| `scope_type` | `VARCHAR(32)` | ✓ | 主鍵 `pk_scope_types` |
| `description` | `VARCHAR(256)` | ✓ | |

* P0 種子：`PLATFORM`、`SELLER`。不用列舉式 CHECK，日後新增 `WAREHOUSE` 只要加一列，不改表。
* 倉庫在別的 Schema，`WAREHOUSE` 的 `scope_id` 不會有外鍵，由程式確認存在（ADR-0008 已接受）。

### 3.4 `roles`（新增）

| 欄位 | 型別 | `NOT NULL` | 說明 |
| ----- | ----- | :-----: | ----- |
| `role_id` | `UUID` | ✓ | 種子角色使用固定值，寫在 migration |
| `role_code` | `VARCHAR(64)` | ✓ | 例如 `SUPER_ADMIN` |
| `realm_type` | `VARCHAR(16)` | ✓ | 這個角色只能指派給哪一種帳號 |
| `scope_type` | `VARCHAR(32)` | ✓ | 這個角色只能用哪一種範圍 |
| `display_name` | `VARCHAR(128)` | ✓ | |
| `is_system` | `BOOLEAN` | ✓ | `true` 代表權限不可經 API 修改 |
| `allows_reserved` | `BOOLEAN` | ✓ | 能不能持有保留權限 |
| `version` | `BIGINT` | ✓ | 對應 API 的 `expectedVersion` |
| `created_at`、`updated_at` | `TIMESTAMPTZ` | ✓ | |

| 約束 | 內容 | 擋下什麼 |
| ----- | ----- | ----- |
| `pk_roles` | `(role_id)` | |
| `uq_roles_code` | `UNIQUE (role_code)` | 代碼重複，對應 `409 ROLE_CODE_EXISTS` |
| `fk_roles_scope_type` | `scope_type` → `scope_types` | 未知的範圍類型 |
| `uq_roles_id_realm_scope` | `UNIQUE (role_id, realm_type, scope_type)` | 供 `account_roles` 的複合外鍵參照 |
| `uq_roles_id_reserved` | `UNIQUE (role_id, allows_reserved)` | 供 `role_permissions` 的複合外鍵參照 |
| `chk_roles_allows_reserved` | `allows_reserved = (role_code = 'SUPER_ADMIN')` | 其他角色宣稱自己能持有保留權限 |
| `chk_roles_realm_type` | `realm_type IN ('BUYER', 'STAFF')` | 未知的 realm |
| `chk_roles_version` | `version >= 1` | |

P0 種子：

| `role_code` | `realm_type` | `scope_type` | `is_system` | `allows_reserved` |
| ----- | ----- | ----- | :-----: | :-----: |
| `SUPER_ADMIN` | `STAFF` | `PLATFORM` | ✓ | ✓ |
| `OPS_ADMIN` | `STAFF` | `PLATFORM` | | |
| `BUYER` | `BUYER` | `PLATFORM` | ✓ | |

角色數量很少，角色清單直接掃描整張表，不另建索引。

### 3.5 `permissions`（新增）

| 欄位 | 型別 | `NOT NULL` | 說明 |
| ----- | ----- | :-----: | ----- |
| `permission_code` | `VARCHAR(128)` | ✓ | 主鍵 `pk_permissions`，例如 `order:ship` |
| `is_reserved` | `BOOLEAN` | ✓ | 只能由 migration 設定 |
| `description` | `VARCHAR(256)` | ✓ | |
| `created_at` | `TIMESTAMPTZ` | ✓ | |

* `uq_permissions_code_reserved`：`UNIQUE (permission_code, is_reserved)`，供 `role_permissions` 的複合外鍵參照。
* 種子與各角色的對應照設計 [7.1 的矩陣](../design/iam.md#71-角色與權限矩陣)（V3 共 24 項，V4、V5 各新增一項，V6 新增八項，共 34 項）。`is_reserved = true` 剛好六項：`iam:role:manage`、`iam:account:create`、`iam:account:disable`、`iam:account:suspend`、`iam:account:unlock`、`payment:refund:manual_settle`。
* 模組二（Catalog）對應之非保留種子權限點共四項，均指派給 `SUPER_ADMIN` 與 `OPS_ADMIN`：
  * `catalog:product:read`：後台查看任何狀態的商品
  * `catalog:product:write`：建立、編輯、改價、新增與修改 SKU
  * `catalog:product:publish`：上架、下架、封存、SKU 停售與恢復
  * `catalog:category:write`：建立、更名、刪除分類
* V5 新增非保留權限 `order:own:confirm_receipt`（確認自己的訂單已收貨），只指派給 `BUYER`。
* V6 新增付款權限，買家兩項、兩個員工系統角色共用五項、人工結案退款僅限 `SUPER_ADMIN`。
* 已被其他角色使用的權限點，要先從那些角色移除，才能改成保留；否則外鍵會擋下。

### 3.6 `role_permissions`（新增）

| 欄位 | 型別 | `NOT NULL` | 說明 |
| ----- | ----- | :-----: | ----- |
| `role_id` | `UUID` | ✓ | |
| `permission_code` | `VARCHAR(128)` | ✓ | |
| `allows_reserved` | `BOOLEAN` | ✓ | 必須與 `roles` 相同 |
| `is_reserved` | `BOOLEAN` | ✓ | 必須與 `permissions` 相同 |
| `created_at` | `TIMESTAMPTZ` | ✓ | |

| 約束 | 內容 |
| ----- | ----- |
| `pk_role_permissions` | `(role_id, permission_code)` |
| `fk_role_permissions_role` | `(role_id, allows_reserved)` → `roles (role_id, allows_reserved)` |
| `fk_role_permissions_permission` | `(permission_code, is_reserved)` → `permissions (permission_code, is_reserved)` |
| `chk_role_permissions_reserved` | `NOT is_reserved OR allows_reserved` |

三條合起來擋下「把保留權限放進其他角色」，填假旗標也不行：

| 寫入 `OPS_ADMIN` + `iam:role:manage` 時填的旗標 | 被哪一條擋下 |
| ----- | ----- |
| 照實填 `allows_reserved = false`、`is_reserved = true` | `chk_role_permissions_reserved` |
| 假裝角色可持有，`allows_reserved = true` | `fk_role_permissions_role` |
| 假裝權限不是保留，`is_reserved = false` | `fk_role_permissions_permission` |

主鍵索引以 `role_id` 開頭，且已包含 `permission_code`，足以服務授權查詢與角色詳情。

### 3.7 `account_roles`（新增）

| 欄位 | 型別 | `NOT NULL` | 說明 |
| ----- | ----- | :-----: | ----- |
| `assignment_id` | `UUID` | ✓ | 主鍵，移除指派的 API 使用 |
| `account_id` | `VARCHAR(128)` | ✓ | |
| `realm_type` | `VARCHAR(16)` | ✓ | 同時用在兩個複合外鍵 |
| `role_id` | `UUID` | ✓ | |
| `scope_type` | `VARCHAR(32)` | ✓ | |
| `scope_id` | `VARCHAR(64)` | | `PLATFORM` 必空，其他類型必填 |
| `seller_id` | `VARCHAR(64)` | | `GENERATED ALWAYS AS (CASE WHEN scope_type = 'SELLER' THEN scope_id END) STORED`，程式不可寫入 |
| `granted_by` | `VARCHAR(128)` | ✓ | 操作者的 `account_id` 或 `SYSTEM` |
| `created_at` | `TIMESTAMPTZ` | ✓ | |

| 約束 | 內容 | 擋下什麼 |
| ----- | ----- | ----- |
| `pk_account_roles` | `(assignment_id)` | |
| `fk_account_roles_account` | `(account_id, realm_type)` → `accounts (account_id, realm_type)` | `realm_type` 填得與帳號不同 |
| `fk_account_roles_role` | `(role_id, realm_type, scope_type)` → `roles (role_id, realm_type, scope_type)` | `realm_type` 或範圍類型與角色不同 |
| `fk_account_roles_seller` | `seller_id` → `sellers` | 不存在的賣家 |
| `chk_account_roles_scope` | `(scope_type = 'PLATFORM') = (scope_id IS NULL)` | 平台角色帶範圍、其他角色漏填範圍 |
| `uq_account_roles_assignment` | `UNIQUE NULLS NOT DISTINCT (account_id, role_id, scope_id)` | 重複指派。一般的 `UNIQUE` 會把兩個空的 `scope_id` 視為不同而放行 |

**跨 realm 為什麼擋得住**：兩個外鍵共用同一個 `realm_type` 欄位。把 `OPS_ADMIN` 指派給買家時，填 `STAFF` 過不了帳號那條，填 `BUYER` 過不了角色那條，沒有任何值能同時通過。PRD 2.2 要求的角色外鍵是 `(role_id, realm_type)`，這裡多了 `scope_type`，要求更嚴格，沒有衝突。

| 索引 | 服務的查詢 |
| ----- | ----- |
| `uq_account_roles_assignment` | 每次請求授權、帳號詳情的角色清單（`account_id` 在最前） |
| `idx_account_roles_role_account (role_id, account_id)` | 計算 `ACTIVE` 的 `SUPER_ADMIN` 人數、Bootstrap 檢查 |

`seller_id` 沒有索引。P0 沒有依賣家查指派的功能，也不刪除賣家；P2 開放店鋪成員管理時再加。

### 3.8 `keycloak_sync_tasks`（新增）

這是 Keycloak 撤銷同步任務表。每個帳號最多一列，記錄「需要同步到第幾版」，不是動作佇列。

| 欄位 | 型別 | `NOT NULL` | 說明 |
| ----- | ----- | :-----: | ----- |
| `account_id` | `VARCHAR(128)` | ✓ | 主鍵，也是 → `accounts` 的外鍵 |
| `requested_version` | `BIGINT` | ✓ | 每次需要同步就加 1，與 `accounts.version` 無關 |
| `synced_version` | `BIGINT` | ✓ | 已完成的版本，第一次建立為 0 |
| `logout_requested` | `BOOLEAN` | ✓ | 要登出全部 Session。任何狀態異動都設為 `true` |
| `unlock_requested` | `BOOLEAN` | ✓ | 要解除暴力破解鎖定 |
| `setup_email_requested` | `BOOLEAN` | ✓ | 要寄設定信 |
| `attempt_count` | `INTEGER` | ✓ | 連續失敗次數，用來計算退避 |
| `next_attempt_at` | `TIMESTAMPTZ` | ✓ | 最早可執行的時間 |
| `pending_since` | `TIMESTAMPTZ` | | 從什麼時候開始等待同步。已同步時為空 |
| `lease_owner` | `VARCHAR(64)` | | 認領者 |
| `lease_until` | `TIMESTAMPTZ` | | 租約到期時間 |
| `last_error` | `VARCHAR(512)` | | 只存錯誤代碼與摘要，不可含 Token、Email 或回應原文 |
| `updated_at` | `TIMESTAMPTZ` | ✓ | |

| 約束 | 內容 |
| ----- | ----- |
| `pk_keycloak_sync_tasks` | `(account_id)` |
| `fk_keycloak_sync_tasks_account` | `account_id` → `accounts` |
| `chk_keycloak_sync_tasks_version` | `synced_version >= 0 AND requested_version >= synced_version` |
| `chk_keycloak_sync_tasks_pending` | `(requested_version > synced_version) = (pending_since IS NOT NULL)` |
| `chk_keycloak_sync_tasks_attempt` | `attempt_count >= 0` |
| `chk_keycloak_sync_tasks_lease` | `(lease_owner IS NULL) = (lease_until IS NULL)` |

| 索引 | 服務的查詢 |
| ----- | ----- |
| `idx_keycloak_sync_tasks_pending (next_attempt_at) WHERE requested_version > synced_version` | worker 撈待同步工作，以及計算最舊的 `pending_since`；已完成的列不進索引 |
| `pk_keycloak_sync_tasks` | 異動時更新、帳號詳情的 `keycloakSync` |

* 沒有 `FAILED` 狀態，也沒有次數上限。
* `pending_since` 的規則：

  | 時機 | 處理 |
  | ----- | ----- |
  | 從已同步變成待同步 | 寫入現在時間 |
  | 已在等待，又有新異動 | 保留原值 |
  | 重試失敗 | 不更新 |
  | 完成，且沒有新異動 | 清空 |
  | 完成，但處理期間又有新異動 | 保留原值 |
  | 租約被接手，`requested_version` 再加 1 | 空的才補上現在時間 |

* 2 分鐘（Warning）與 5 分鐘（Critical）的告警，都以最舊的 `pending_since` 起算。不可用 `updated_at` 或 `next_attempt_at`，兩者每次重試都會更新。
* `keycloakSync` 也以這張表判斷：沒有資料列或已同步時為 `SYNCED`，待同步時為 `PENDING`，`pending_since` 超過 2 分鐘仍在重試時為 `DELAYED`。

### 3.9 `keycloak_event_cursors`（新增）

| 欄位 | 型別 | `NOT NULL` | 說明 |
| ----- | ----- | :-----: | ----- |
| `realm_type` | `VARCHAR(16)` | ✓ | `BUYER`、`STAFF` |
| `stream` | `VARCHAR(16)` | ✓ | `USER`、`ADMIN` |
| `pulled_until` | `TIMESTAMPTZ` | | 游標：已完整拉取到什麼時間，填該輪查詢的結束時間（`dateTo`）。下次從這裡減 5 分鐘開始拉 |
| `last_success_at` | `TIMESTAMPTZ` | | 上次整輪成功的時間，超過 10 分鐘告警 |
| `lease_owner` | `VARCHAR(64)` | | 認領者 |
| `lease_until` | `TIMESTAMPTZ` | | 租約到期時間 |

| 約束 | 內容 |
| ----- | ----- |
| `pk_keycloak_event_cursors` | `(realm_type, stream)` |
| `chk_keycloak_event_cursors_realm` | `realm_type IN ('BUYER', 'STAFF')` |
| `chk_keycloak_event_cursors_stream` | `stream IN ('USER', 'ADMIN')` |
| `chk_keycloak_event_cursors_lease` | `(lease_owner IS NULL) = (lease_until IS NULL)` |

* migration 先建立四列（兩種 realm × 兩種 stream），`pulled_until` 與 `last_success_at` 都留空。
* `pulled_until` 為空代表第一次拉取：從 7 天前開始，**不寫**缺口紀錄。
* `last_success_at` 為空時，停擺告警從程式啟動時間起算。
* `pulled_until` 不可改填最後一筆事件的時間。staff realm 可能連續 7 天沒有事件，那樣會被誤判為漏拉。
* 主鍵索引已足夠。

### 3.10 `audit_logs`（變更）

| 欄位 | 型別 | `NOT NULL` | 狀態 | 說明 |
| ----- | ----- | :-----: | ----- | ----- |
| `audit_id` | `UUID` | ✓ | 現況 | 主鍵，UUIDv7 |
| `actor_id` | `VARCHAR(128)` | ✓ | 現況 | 系統操作填 `SYSTEM` |
| `actor_role` | `VARCHAR(64)` | ✓ | 現況 | 主要角色代碼 |
| `actor_realm` | `VARCHAR(64)` | ✓ | 現況 | |
| `action` | `VARCHAR(128)` | ✓ | 現況 | |
| `resource_type` | `VARCHAR(64)` | ✓ | 現況 | 即 PRD 的 `target_type` |
| `resource_id` | `VARCHAR(128)` | ✓ | 現況 | 即 PRD 的 `target_id` |
| `outcome` | `VARCHAR(16)` | ✓ | **變更** | CHECK 增加 `FAILED` |
| `before_state`、`after_state` | `JSONB` | | 現況 | 只放白名單欄位；登入、登出為空 |
| `reason` | `VARCHAR(512)` | | 現況 | 必填與 5 至 500 字由 API 檢查；事件類沒有原因 |
| `metadata` | `JSONB` | | 現況 | |
| `correlation_id` | `VARCHAR(128)` | ✓ | 現況 | |
| `trace_id` | `VARCHAR(64)` | | 現況 | |
| `created_at` | `TIMESTAMPTZ` | ✓ | 現況 | 寫入時間 |
| `source` | `VARCHAR(16)` | ✓ | **新增** | `DEFAULT 'MERCATO'`；另一個值是 `KEYCLOAK` |
| `source_event_key` | `VARCHAR(64)` | | **新增** | 去重鍵：`kc_<事件 ID>` 或 `gap:...`。`MERCATO` 必空，`KEYCLOAK` 必填 |
| `occurred_at` | `TIMESTAMPTZ` | | **新增** | 事件發生時間。`MERCATO` 必空，`KEYCLOAK` 必填 |

| 約束與保護 | 狀態 | 內容 |
| ----- | ----- | ----- |
| `pk_audit_logs` | 現況 | `(audit_id)` |
| `chk_audit_logs_outcome` | **變更** | `outcome IN ('SUCCESS', 'DENIED', 'FAILED')` |
| `chk_audit_logs_source` | **新增** | `source IN ('MERCATO', 'KEYCLOAK')` |
| `chk_audit_logs_source_event` | **新增** | `source = 'KEYCLOAK'` 時，`source_event_key` 與 `occurred_at` 都要有值；`source = 'MERCATO'` 時兩者都為空 |
| `trg_audit_logs_prevent_mutation`、`trg_audit_logs_prevent_truncate` | 現況 | 擋下 `UPDATE`、`DELETE`、`TRUNCATE`。防不了資料庫超級使用者 |

| 索引 | 狀態 | 服務的查詢 |
| ----- | ----- | ----- |
| `idx_audit_logs_created_at (created_at DESC)` | 現況 | 依寫入時間查詢。審計清單改用下方的新索引 |
| `idx_audit_logs_actor_created (actor_id, created_at DESC)` | 現況 | 依操作者查詢 |
| `idx_audit_logs_resource (resource_type, resource_id, created_at DESC)` | 現況 | 依對象查詢；判斷 `metadata.initialCredential` 時查該帳號先前的 `REGISTER`、`PASSWORD_CHANGED` |
| `idx_audit_logs_correlation (correlation_id)` | 現況 | 依關聯碼查詢 |
| `idx_audit_logs_event_time ((COALESCE(occurred_at, created_at)) DESC, audit_id DESC)` | **新增** | 審計清單的時間篩選、排序與游標分頁 |
| `uq_audit_logs_source_event (source, source_event_key) WHERE source_event_key IS NOT NULL` | **新增** | 唯一，擋下重複的 Keycloak 事件 |

* 既有資料**不能回填**，trigger 會擋 `UPDATE`。`source` 靠預設值補上，`occurred_at` 保持空值，符合新的 CHECK。
* `source` 有預設值 `MERCATO`，寫入 Keycloak 事件時必須明確填 `KEYCLOAK`，漏填會被 CHECK 擋下。
* `AUDIT_EVENT_GAP` 由我們的程式產生，但 `source` 一律填 `KEYCLOAK`，`occurred_at` 填缺口起點。
* 命中敏感鍵名時剔除該欄；`reason`、`resource_id` 與 `metadata` 文字中的憑證改為 `[REDACTED]`。兩者都照常寫入，並遞增計數、寫 `ERROR`、發告警，不擋下整筆紀錄。完整規則與限制見設計第六節。
* 文字欄位一律移除控制字元，`reason` 的換行與 Tab 改成空白；`metadata` 只移除 NUL。
* `source_event_key` 的唯一索引有條件，`ON CONFLICT` 必須寫出同樣的條件才能對上：

  ```sql
  INSERT INTO mercato_iam.audit_logs (...) VALUES (...)
  ON CONFLICT (source, source_event_key) WHERE source_event_key IS NOT NULL DO NOTHING
  RETURNING audit_id;
  ```

  沒有回傳 `audit_id` 代表事件已存在，這時不可再寫 `audit_client_info`，否則外鍵會失敗。

### 3.11 `audit_client_info`（新增）

IP 與 User-Agent 是個資，需要到期清除，而 `audit_logs` 永遠不能刪改，所以分成兩張表。

| 欄位 | 型別 | `NOT NULL` | 說明 |
| ----- | ----- | :-----: | ----- |
| `audit_id` | `UUID` | ✓ | 主鍵，也是 → `audit_logs` 的外鍵 |
| `ip_address` | `VARCHAR(45)` | | 45 字元可容納 IPv6 |
| `user_agent` | `VARCHAR(512)` | | Keycloak 事件沒有這項，為空 |
| `purge_after` | `TIMESTAMPTZ` | ✓ | 寫入時間加 180 天，由程式計算 |

| 約束與保護 | 內容 |
| ----- | ----- |
| `pk_audit_client_info` | `(audit_id)`，一筆審計最多一列 |
| `fk_audit_client_info_audit` | `audit_id` → `audit_logs` |
| 防竄改 trigger | 擋下 `UPDATE`、`TRUNCATE`，以及 `purge_after` 之前的 `DELETE` |

| 索引 | 服務的查詢 |
| ----- | ----- |
| `idx_audit_client_info_purge_after (purge_after)` | 每日清除：分批刪除 `purge_after <= now()` 的列 |
| `pk_audit_client_info` | 查審計時以 `audit_id` 帶出 IP |

* 外鍵只限制被參照的 `audit_logs`。刪除這張表的列不會動到審計主體，也不會觸發它的 trigger。
* 資料庫沒有約束能保證 `purge_after` 剛好是 180 天，要由測試把關。
* 清除每天執行一次，每批最多 1,000 列，各自一個短交易，並略過其他實例正在刪除的列。資料最多留 181 天，這是可接受的誤差。查詢審計時不另外過濾 `purge_after`。
* trigger 與清除 SQL 都用資料庫時間 `now()`，兩邊的判斷才會一致。測試無法靠假時鐘快轉，改為直接寫入 `purge_after` 已過期的資料。
* 與審計在同一個交易寫入。

### 3.12 `users_profile`（現況，之後移除）

| 欄位 | 型別 | `NOT NULL` |
| ----- | ----- | :-----: |
| `subject_id` | `VARCHAR(128)` | ✓ |
| `realm` | `VARCHAR(64)` | ✓ |
| `display_name` | `VARCHAR(128)` | |
| `email` | `VARCHAR(256)` | |
| `status` | `VARCHAR(24)` | ✓ |
| `created_at`、`updated_at` | `TIMESTAMPTZ` | ✓ |

目前沒有任何 Java 程式讀寫，正常是 0 筆，因此**不複製**到 `accounts`。若有任何資料，migration 直接中止，由人處理。

## 四、主要查詢

### 4.1 每次請求授權

```sql
SELECT a.status, ar.scope_type, ar.scope_id, rp.permission_code
FROM mercato_iam.accounts a
LEFT JOIN mercato_iam.account_roles ar ON ar.account_id = a.account_id
LEFT JOIN mercato_iam.role_permissions rp ON rp.role_id = ar.role_id
WHERE a.account_id = :sub AND a.realm_type = :realmType;
```

依序使用 `accounts` 主鍵、`uq_account_roles_assignment`、`pk_role_permissions`。不加鎖，必須走主庫，p95 目標 5 毫秒。

* 沒有任何列：帳號不存在。買家走 [5.5](#55-買家首次建檔)，員工回 `403`。
* 有列但 `permission_code` 為空：帳號存在但沒有權限。

### 4.2 查詢與索引對照

| 查詢 | 使用的索引 |
| ----- | ----- |
| 每次請求授權 | `pk_accounts`、`uq_account_roles_assignment`、`pk_role_permissions` |
| 後台帳號清單 | 沒有 `status`：`idx_accounts_realm_created`。有 `status`：由 PostgreSQL 依資料分布在 `idx_accounts_list` 與 `idx_accounts_realm_created` 之間選擇，例如買家幾乎全是 `ACTIVE` 時會用後者；兩者都不必另外排序 |
| 後台依 Email 查詢 | `idx_accounts_email_lower` |
| `ACTIVE` 的 `SUPER_ADMIN` 人數 | `uq_roles_code`、`idx_account_roles_role_account`、`pk_accounts` |
| 待同步工作、最舊的等待時間 | `idx_keycloak_sync_tasks_pending` |
| 審計清單、時間篩選與分頁 | `idx_audit_logs_event_time` |
| 審計依操作者、對象或關聯碼篩選 | 對應的現有索引先縮小範圍，再依事件時間排序 |
| Keycloak 事件去重 | `uq_audit_logs_source_event` |
| 清除過期 IP | `idx_audit_client_info_purge_after` |

### 4.3 審計清單分頁

排序、時間篩選與游標都用同一個運算式，寫法必須與索引一致才用得到索引：

```sql
SELECT ... FROM mercato_iam.audit_logs
WHERE (COALESCE(occurred_at, created_at), audit_id) < (:cursorTime, :cursorAuditId)
ORDER BY COALESCE(occurred_at, created_at) DESC, audit_id DESC
LIMIT :limit;
```

* 第一頁不帶 `WHERE` 的游標條件。游標要保留微秒，捨去成毫秒會漏掉資料。
* 較晚拉到的事件會依發生時間插入較舊的位置。已翻過的頁面不會再出現，重新查詢才看得到。
* 現有的 `AuditLogRepository.findRecent` 依 `created_at` 排序，要一併修改。

## 五、交易與鎖

### 5.1 共同規則

* 隔離等級維持 `READ COMMITTED`。這個等級下，**每一句 SQL** 都會看到執行當下最新的已提交資料。
* **鎖順序固定**：`SUPER_ADMIN` 角色列 → 其他角色列（依 `role_id`）→ 帳號列（依 `account_id`）→ `account_roles` → 審計與待同步工作。後台寫入共用同一個取鎖入口。
* **HTTP 期間不持有資料庫鎖與交易**，包含呼叫 Keycloak。
* **寫入待同步工作前一定要先鎖帳號列**，包含不改帳號狀態的操作。新增工作列時，外鍵會對帳號列取 `FOR KEY SHARE`，與停權持有的 `FOR UPDATE` 互斥。若先寫工作列，就會一邊占著工作列、一邊等帳號列，和「先鎖帳號、再寫工作列」的停權互相死結。登出所有裝置只鎖自己的帳號列，員工也不取 `SUPER_ADMIN` 角色列；等鎖逾時回 `503`。
* 成功的審計與業務在同一個交易；`DENIED` 用獨立交易，並且先回滾業務交易再寫，避免持鎖時又占用第二條連線。

| 操作 | 同一個交易內的寫入 | 取得的鎖 |
| ----- | ----- | ----- |
| 停用、啟用員工 | `accounts`、`audit_logs`、`audit_client_info`、`keycloak_sync_tasks` | `SUPER_ADMIN` 角色列 → 帳號列 |
| 停權、解封買家 | 同上 | 只鎖帳號列 |
| 員工開帳 | `accounts`、`account_roles`、審計、`keycloak_sync_tasks` | `SUPER_ADMIN` 角色列 |
| 指派、移除角色 | `account_roles`、審計 | `SUPER_ADMIN` 角色列 → 該角色列 → 帳號列 |
| 建立角色、修改角色權限 | `roles`、`role_permissions`、審計 | `SUPER_ADMIN` 角色列 → 該角色列 |
| 登出所有裝置、解鎖、重寄設定信 | `keycloak_sync_tasks`、審計 | 帳號列 → 該帳號的工作列 |
| Bootstrap | 同員工開帳 | `SUPER_ADMIN` 角色列，取得後再檢查一次是否已有指派 |
| 買家首次建檔 | `accounts`、`account_roles`、審計 | 不先取鎖，靠唯一約束 |

### 5.2 最後一位 `ACTIVE` 的 `SUPER_ADMIN`

資料庫沒有約束能表達「至少留一位」，完全依靠以下順序。所有步驟在同一個交易：

```sql
BEGIN;

-- 1. 先取鎖。所有會影響人數的操作都鎖同一列，因此會排隊。
SELECT role_id FROM mercato_iam.roles
WHERE role_code = 'SUPER_ADMIN' FOR UPDATE;

-- 2. 鎖定目標帳號，確認狀態轉換合法。
SELECT status, version FROM mercato_iam.accounts
WHERE account_id = :target FOR UPDATE;

-- 3. 取得鎖之後才計數，必須是另一句 SQL。
SELECT count(DISTINCT a.account_id)
FROM mercato_iam.account_roles ar
JOIN mercato_iam.accounts a ON a.account_id = ar.account_id
WHERE ar.role_id = :superAdminRoleId
  AND a.status = 'ACTIVE'
  AND a.account_id <> :target;
-- 目標是 ACTIVE 的 SUPER_ADMIN，且結果為 0：ROLLBACK，回 409 LAST_SUPER_ADMIN

-- 4. 再確認操作者仍是 ACTIVE 且有權限，否則 ROLLBACK，回 403。
-- 5. 更新 accounts（version 加 1）、寫入審計、寫入待同步工作。
COMMIT;
```

**兩個交易為什麼不會同時通過**：A 停用 B、B 停用 A 同時發生時：

1. 交易 1 先拿到 `SUPER_ADMIN` 角色列的鎖，交易 2 停在步驟 1。
2. 交易 1 算出扣掉 B 還有 A 一位，停用 B 並提交，鎖才釋放。
3. 交易 2 這時才執行步驟 3，看到的是 B 已停用的最新資料，扣掉 A 剩 0 位，因此回滾。

容易做錯的地方：

| 錯誤做法 | 後果 |
| ----- | ----- |
| 先計數再取鎖，或把計數與 `FOR UPDATE` 寫成同一句 | 計數用的是等鎖之前的資料，兩邊都會通過 |
| 只鎖各自的目標帳號列 | 兩個交易鎖的是不同列，不會互相等待 |
| 改用 `REPEATABLE READ` | 快照在第一句就固定，等到鎖之後仍看到舊資料 |
| 取鎖前已用 ORM 載入帳號，取鎖後沒有重新讀取 | 快取中的狀態是舊的 |
| 某條寫入路徑沒有先取這把鎖 | 規則可被繞過，因此一定要共用取鎖入口 |

* **步驟 4 不可省略**。有 A、B、C 三位時，A 停用 B 後，B 已在等鎖的「停用 C」仍能通過人數檢查，只有重新確認操作者才擋得住。檢查順序是先最後一位、再操作者。
* 移除角色使用同一段流程，把步驟 5 換成刪除 `account_roles`。改自己的角色在取鎖之前就回 `403 SELF_ROLE_CHANGE_FORBIDDEN`。
* **與外鍵的互動**：新增 `account_roles` 時，PostgreSQL 會對被參照的角色列取 `FOR KEY SHARE`，與 `FOR UPDATE` 互斥。持鎖期間，其他人無法新增同一個角色的指派，但可以新增其他角色的指派，所以買家建檔不受 `SUPER_ADMIN` 這把鎖影響。

### 5.3 停權與撤銷任務

狀態、審計與待同步工作**在同一個交易寫入**，三者一起成功或一起消失。若等呼叫 Keycloak 失敗才寫入工作，程式在 commit 後當機就會漏掉撤銷。

```sql
-- 同一個交易內，帳號列已鎖定、狀態已更新、審計已寫入
INSERT INTO mercato_iam.keycloak_sync_tasks AS t
    (account_id, requested_version, synced_version, logout_requested,
     unlock_requested, setup_email_requested, attempt_count, next_attempt_at,
     pending_since, updated_at)
VALUES (:accountId, 1, 0, TRUE, FALSE, FALSE, 0, :now, :now, :now)
ON CONFLICT (account_id) DO UPDATE SET
    requested_version = t.requested_version + 1,
    logout_requested  = TRUE,
    attempt_count     = 0,
    next_attempt_at   = EXCLUDED.next_attempt_at,
    pending_since     = COALESCE(t.pending_since, EXCLUDED.pending_since),
    updated_at        = EXCLUDED.updated_at;
```

* `pending_since` 用 `COALESCE`：已在等待就保留最早的時間，已同步時才寫入現在時間。
* 更新時**不清除**其他標記，也不動租約。例如尚未寄出的設定信不會因為停用而消失。
* 併發停權與解封會在帳號列排隊，後到的依最新狀態判斷。要求轉到目前的狀態視為重複，不加版本、不寫審計，也不寫工作。
* commit 就是撤權的生效點，不等 Keycloak。

### 5.4 worker 的短交易

| 階段 | 交易 | 內容 |
| ----- | ----- | ----- |
| 認領 | 短交易 | 選出待同步、`next_attempt_at` 已到、沒有有效租約的列，用 `FOR UPDATE SKIP LOCKED`；寫入 `lease_owner` 與 60 秒租約，記下當時的 `requested_version` 為 V |
| 執行 | 無交易 | 讀取帳號目前的狀態與標記，再呼叫 Keycloak。單次逾時 5 秒，整筆上限 20 秒 |
| 完成 | 短交易 | 確認 `lease_owner` 仍是自己，把 `synced_version` 設為 V 並釋放租約 |
| 失敗 | 短交易 | 確認租約，`attempt_count` 加 1，寫入 `last_error` 與下次時間，釋放租約。不更新 `pending_since`。處理期間已有新異動（`requested_version` 大於 V）時，次數與下次時間都保留新異動寫入的值，因此會立即重試 |

```sql
-- 完成。等號右邊使用更新前的值，標記只在沒有新異動時才清除。
UPDATE mercato_iam.keycloak_sync_tasks SET
    synced_version        = :v,
    logout_requested      = logout_requested      AND requested_version > :v,
    unlock_requested      = unlock_requested      AND requested_version > :v,
    setup_email_requested = setup_email_requested AND (requested_version > :v OR :keepSetupEmail),
    pending_since         = CASE WHEN requested_version > :v THEN pending_since END,
    attempt_count = 0, last_error = NULL,
    lease_owner = NULL, lease_until = NULL, updated_at = :now
WHERE account_id = :accountId AND lease_owner = :me;
```

* `:keepSetupEmail` 在帳號不是 `ACTIVE` 時為 `TRUE`。停用中的帳號不能寄設定信，所以保留標記，這一列仍算已同步；重新啟用時會再次同步，那時才寄出。登出與解鎖標記照常清除。
* 完成或失敗的更新只要是 0 列，就代表租約已被別人接手，自己較晚的 HTTP 可能蓋掉對方的結果；失敗的請求也可能已經改到 Keycloak。這時要讓它再同步一次。對方可能已經完成並清空 `pending_since`，所以同樣要用 `COALESCE` 補上：

  ```sql
  UPDATE mercato_iam.keycloak_sync_tasks SET
      requested_version = requested_version + 1,
      pending_since     = COALESCE(pending_since, :now),
      updated_at        = :now
  WHERE account_id = :accountId;
  ```

* `requested_version` 仍大於 V 時，這一列留在待同步索引內，會再次被認領。
* `lease_owner` 每次認領都要不同，不可只用主機名稱，否則同一個實例的舊執行緒會被誤認為仍持有租約。
* worker 不鎖 `accounts`，管理交易則是先鎖帳號、再更新工作列，因此兩者不會互相死結。

### 5.5 買家首次建檔

同一個交易依序寫入 `accounts`、`BUYER` 指派與審計，前兩者都用 `INSERT ... ON CONFLICT DO NOTHING`。

* 50 個請求同時到達時，後面的會等第一個交易結束。寫入 `accounts` 得到 0 列的請求，不再寫指派與審計，直接重新查詢授權。
* 只在 `accounts` 沒有資料列時建檔。帳號已存在但沒有角色時**不補**，避免把撤掉的角色加回來。

### 5.6 事件拉取與清除

* **事件拉取**：短交易以 `FOR UPDATE SKIP LOCKED` 認領游標列並設定租約，HTTP 期間不持鎖。每頁一個交易，寫入 `audit_logs` 與對應的 `audit_client_info`。整段完成後，確認租約仍屬於自己才把 `pulled_until` 推進到本輪的 `dateTo`。中途當機就從舊游標重做，由去重鍵擋下重複。
  * 每頁的交易先延長租約並鎖住游標列；租約已被別人取走就整頁放棄。
  * 翻頁以上一頁最後一筆的時間為新的 `dateFrom`，不用筆數位移，因為 Keycloak 會同時刪除過期事件。
  * 距離 `pulled_until` 不到 30 秒就不認領，所以多個實例合計仍是每 30 秒一次。
* **每日比對**：`pulled_until` 跨過 UTC 01:00 的那一輪，另外重讀前一個 UTC 日，完成後才推進游標。不需要另存狀態，失敗就在下一輪重做。
* **缺口紀錄**：`AUDIT_EVENT_GAP` 與推進游標在同一個交易。
* **IP 清除**：每天執行，可分批，每批一個交易，以資料庫時間判斷是否到期。重複執行沒有副作用。

## 六、由現況演進

V1、V2 不修改。依設計 [4.4](../design/iam.md#44-由-v2-演進) 的順序：

| 步驟 | 內容 | 注意事項 |
| ----- | ----- | ----- |
| 1 | 檢查 `users_profile`，有任何資料就中止 | 丟出例外讓整個 migration 回滾，由人處理。不寫複製邏輯 |
| 2 | 建立新表，寫入種子 | 先 `scope_types`，再 `roles`、`permissions`，最後 `role_permissions`；另建立 `keycloak_event_cursors` 的四列 |
| 3 | 擴充 `audit_logs`，建立 `audit_client_info` | 只新增欄位與放寬 CHECK，不可用 `UPDATE` 回填 |
| 4 | 下一個版本以獨立 migration 刪除 `users_profile` | 先確認沒有舊實例 |

**`FAILED` 的部署順序**：現有的 [`AuditLogRepository`](../../mercato-core/modules/iam/src/main/java/io/github/joe830507/mercato/iam/internal/audit/AuditLogRepository.java) 以 `AuditOutcome.valueOf` 讀取結果，舊程式讀到 `FAILED` 會丟出例外，審計查詢因此失敗。必須等所有實例都認得 `FAILED`，才能開始寫入；寫入之後也不能退回舊版程式，因為這些列刪不掉。事件拉取是第一個寫入 `FAILED` 的功能，因此預設關閉，所有實例都升級後才以 `MERCATO_IAM_EVENT_PULL_ENABLED=true` 開啟。

舊程式寫入 `audit_logs` 時不會帶 `source`，由預設值補上，不受影響。

### 驗證紀錄

2026-12-29 以 PostgreSQL 16.15 容器套用 V1、V2 與本文主要結構的草稿，結果如下：

| 項目 | 結果 |
| ----- | ----- |
| 跨 realm 指派（`realm_type` 填 `BUYER` 或 `STAFF`） | 兩種都被外鍵拒絕 |
| 範圍類型不符、賣家不存在、範圍漏填、重複指派 | 全部被拒絕 |
| 保留權限放進 `OPS_ADMIN`，含兩種假旗標 | 全部被拒絕 |
| 非 `DEACTIVATED` 填 `anonymized_at`、狀態與 realm 不符、修改已有指派的帳號 `realm_type` | 全部被拒絕 |
| 重複的 `source_event_key` | 只留下一筆 |
| `audit_client_info` 到期前刪除、`UPDATE`、`TRUNCATE` | 全部被擋；到期後可刪除，`audit_logs` 不變 |
| 兩個連線同時互相停用 `SUPER_ADMIN` | 只有一邊成功，另一邊算出剩 0 位 |
| 持有 `SUPER_ADMIN` 角色列的鎖時新增指派 | 同角色被擋住等待，`BUYER` 角色不受影響 |
| 5.3、5.4 的 SQL 與 `pending_since` | 重複異動保留原值；完成時若有新異動保留，全部同步才清空；完成後被接手的情況會重新補上；版本與 `pending_since` 不一致時被 CHECK 拒絕 |
| `source` 與 `source_event_key`、`occurred_at` 的組合 | 不符的全部被拒絕，既有資料通過 |
| 帳號清單兩種篩選、審計清單分頁 | 各自使用對應的索引，沒有額外排序 |
| `users_profile` 有一筆資料時的中止檢查 | migration 失敗並回滾 |

索引效能、worker 認領與租約接手，以及買家併發建檔不在這次驗證範圍，由實作的整合測試涵蓋。

## 七、審查裁定

第一版列出的 14 項待確認，已由 Tech Lead 全部裁定，內容都已寫入前面各節。只有「原 Email 能否重新註冊」留給 P1。

| # | 問題 | 裁定 | 位置 |
| ----- | ----- | ----- | ----- |
| Q1 | 本文補上的 CHECK 是否採用 | 全部採用 | [第三節](#三資料表) |
| Q2 | `version` 的起始值 | 從 1 開始 | [1.3](#13-共同規則) |
| Q3 | `BUYER` 角色的範圍類型 | `PLATFORM` | [3.4](#34-roles新增) |
| Q4 | 待同步工作的等待時間從何時算起 | 新增 `pending_since` 與對應的 CHECK，兩個告警都由此起算 | [3.8](#38-keycloak_sync_tasks新增)、[5.3](#53-停權與撤銷任務)、[5.4](#54-worker-的短交易) |
| Q5 | 事件游標推進到哪裡 | 記本輪的 `dateTo`，欄位改名為 `pulled_until`。migration 建立四列且時間留空；第一次從 7 天前拉，不寫缺口紀錄；`last_success_at` 為空時從程式啟動時間起算 | [3.9](#39-keycloak_event_cursors新增) |
| Q6 | `AUDIT_EVENT_GAP` 的 `source` | `KEYCLOAK`，並加 CHECK 約束來源與兩個事件欄位的關係 | [3.10](#310-audit_logs變更) |
| Q7 | 180 天的誤差與到期判斷的時間來源 | 接受最多 181 天，查詢不另過濾；trigger 與清除 SQL 用資料庫時間；測試改用已到期的資料 | [3.11](#311-audit_client_info新增) |
| Q8 | `users_profile` 有資料時怎麼處理 | 不複製，有任何資料就中止 migration | [3.12](#312-users_profile現況之後移除) |
| Q9 | 註銷與去識別化 | P0 不變。P1 先轉 `DEACTIVATED`，再把 Email 與姓名清成空值，不用含帳號 ID 的假 Email。**原 Email 能否重新註冊仍待 P1 決定** | [3.1](#31-accounts新增) |
| Q10 | 帳號清單的篩選 | `realmType` 必填，Email 完整比對 | [3.1](#31-accounts新增) |
| Q11 | 審計清單的時間依據 | 排序、篩選與游標都用 `COALESCE(occurred_at, created_at)`，再比 `audit_id`，並新增運算式索引 | [3.10](#310-audit_logs變更)、[4.3](#43-審計清單分頁) |
| Q12 | 命中敏感鍵名 | 剔除該欄後照常寫入，並計數、寫 `ERROR`、發告警；文字中的憑證則遮蔽 | [3.10](#310-audit_logs變更) |
| Q13 | 沒有同步工作列時的 `keycloakSync` | `SYNCED` | [3.8](#38-keycloak_sync_tasks新增) |
| Q14 | `reason` 的欄位長度 | 維持 `VARCHAR(512)` | [3.10](#310-audit_logs變更) |

審查另外裁定：新增 `idx_accounts_realm_created`，`idx_accounts_list` 的 `account_id` 改為 `DESC`。

以下文件的文字與裁定不同，不在本 PR 修改，需另行同步：

* PRD `IAM-FR-008`：去識別化的範例仍是 `deleted_<accountId>@anonymized.local`（Q9）。
* 維運基線 `IAM-NFR-002`：仍寫「遇違規資料阻擋寫入」（Q12）。
* UI Spec：`reason` 上限仍是 512 字，下限提案為 1；API 規則是 5 至 500 字（Q14）。
