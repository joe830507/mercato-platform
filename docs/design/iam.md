# 會員與權限（IAM）系統分析與設計

> **依據**：[IAM PRD & SRS](../iam/prd-srs.md)（以下簡稱 PRD）與 [`mercato.md`](../mercato.md)。需求內容不在此重抄，只寫怎麼做。
> **狀態**：草案。架構取捨見 [ADR-0008](../adr/ADR-0008-identity-and-authorization-boundary.md)、[ADR-0009](../adr/ADR-0009-immediate-revocation-and-keycloak-sync.md)、[ADR-0010](../adr/ADR-0010-login-event-auditing.md)。
> **查證基準**：Keycloak 以升級目標 **26.8.4** 為準（compose 目前仍是 26.1，見 [D18](#十需求差異與決定)）；PostgreSQL 是 16（實測 16.15）。標「實測」的行為在 2026-12-29 以這兩個版本的容器驗證；標「待驗證」的尚未確認。
> **版本更新**：本機 Compose 與 Testcontainers 已升級至 PostgreSQL 18.7。下列 16.15 實測紀錄保留原測試版本。

## 一、範圍、現況與差距

範圍是 PRD 的 P0，加上 P1 註銷的狀態與契約預留。不含 OpenAPI 與 migration SQL。P0 的畫面只有 Keycloak 頁面，自製 SPA 排在 P1，見 [5.7](#57-p0-的畫面範圍)。

| 項目 | 現況 | 差距 |
| ----- | ----- | ----- |
| 授權依據 | Token 內的角色，見 [`MercatoJwtAuthenticationConverter`](../../mercato-core/modules/iam/src/main/java/io/github/joe830507/mercato/iam/internal/security/MercatoJwtAuthenticationConverter.java) | 改查資料庫的狀態與權限點 |
| 路徑規則 | 寫死 `ADMIN`、`OPERATOR`、`BUYER`，見 [`IamSecurityConfiguration`](../../mercato-core/modules/iam/src/main/java/io/github/joe830507/mercato/iam/internal/security/IamSecurityConfiguration.java) 與各 Controller 的 `@PreAuthorize` | 改成權限點，步驟見[第八節](#八從-adminoperator-過渡到權限點) |
| 帳號資料 | [V2](../../mercato-core/modules/iam/src/main/resources/db/migration/iam/V2__create_iam_tables.sql) 的 `users_profile`，**沒有任何 Java 程式讀寫** | 由 `accounts` 取代，見 [4.4](#44-由-v2-演進) |
| 審計 | V2 的 `audit_logs` 與 [`DefaultAuditLogWriter`](../../mercato-core/modules/iam/src/main/java/io/github/joe830507/mercato/iam/internal/audit/DefaultAuditLogWriter.java)；trigger 與兩種交易語意已完成 | 欄位與敏感資料過濾不足，見[第六節](#六審計) |
| Keycloak 設定 | [兩個 realm JSON](../../mercato-infra/local/keycloak/mercato-buyer-realm.json) 只有基本登入 | 沒有 `verifyEmail`、SMTP、Brute Force、強制 TOTP、事件保存；`directAccessGrantsEnabled` 仍開啟 |
| Keycloak Admin API | 沒有整合 | 新增同步流程，見 [5.2](#52-停權與-keycloak-同步) |
| 入口層 | [compose](../../mercato-infra/local/compose.yaml) 直接公開 Keycloak 的 `8180` | 沒有可做 IP 限流的反向代理 |

## 二、系統分析

### 2.1 責任分工

| 事項 | Keycloak | `mercato_iam` |
| ----- | ----- | ----- |
| 密碼、TOTP、登入 Session、Refresh Token | 唯一擁有者 | 不接觸，也沒有收密碼的 API |
| 註冊、登入、忘記密碼、改密碼、綁定 MFA 的畫面 | Keycloak theme | 不提供 |
| 你是誰（`iss`、`sub`、`email_verified`） | 簽發 Token | 驗證 Token |
| 帳號能不能用 | 只是副本，用來擋登入與換發 | **唯一依據** |
| 角色、權限點、範圍 | 不使用 | **唯一依據** |
| 登入類事件 | 產生並短期保存 | 定期拉取後寫入審計 |

* 登入採 Authorization Code + PKCE，瀏覽器直接導向 Keycloak。這些頁面回 HTML，不適用 RFC 9457；[錯誤語意](#73-錯誤碼)只規範 mercato API。
* `account_id` 就是 Keycloak 的 `sub`。
* 訪客、系統排程、金流 Webhook 都不建帳號或角色。系統操作在審計以 `SYSTEM` 標示；Webhook 由付款模組驗簽。

### 2.2 元件圖

```mermaid
flowchart LR
    FE["瀏覽器與 API 工具<br/>自製 SPA 排 P1"]
    subgraph EDGE["入口層（待建）"]
        GW["反向代理<br/>單一 IP 5 分鐘 20 次"]
    end
    subgraph KC["Keycloak 26.8.4"]
        BR["mercato-buyer realm<br/>註冊、登入、改密碼"]
        SR["mercato-staff realm<br/>登入、強制 TOTP"]
    end
    subgraph CORE["mercato-core"]
        SEC["授權檢查<br/>每次請求"]
        MOD["業務模組<br/>catalog、cart、ordering"]
        API["iam.api"]
        MGMT["IAM 管理服務"]
        SYNC["Keycloak 同步 worker"]
        PULL["Keycloak 事件拉取"]
        AUD["AuditLogWriter"]
    end
    DB[("mercato_iam")]
    MAIL["SMTP"]

    FE -- "登入、換發 Token" --> GW --> KC
    FE -- "Bearer Token" --> SEC
    SEC -- "JWKS" --> KC
    SEC -- "狀態與權限" --> DB
    SEC --> MOD
    SEC --> MGMT
    MOD --> API
    MGMT --> DB
    MGMT --> AUD --> DB
    MGMT -. "只有開帳與初始化：建立停用的使用者" .-> SR
    SYNC -- "讀取待同步工作" --> DB
    SYNC -- "Admin API" --> KC
    PULL -- "events API" --> KC
    PULL --> AUD
    KC --> MAIL
```

### 2.3 Keycloak 服務帳號

每個 realm 各建兩個 confidential client，只授予該 realm 的 `realm-management` 角色（[官方說明](https://www.keycloak.org/docs/26.8.4/server_admin/#_per_realm_admin_permissions)），不使用 `master` realm 的管理員：

| Client | 角色 | 用途 |
| ----- | ----- | ----- |
| `mercato-iam-sync` | `manage-users` | 建立、啟用、停用、登出、解鎖、寄信 |
| `mercato-audit-reader` | `view-events` | 讀取事件與事件設定 |

兩個 client 的共同設定，已在 26.8.4 實測可用：

* **必須指派 `kc-admin-api` client scope**。[26.8.2 起](https://www.keycloak.org/docs/26.8.4/upgrading/#admin-rest-api-now-enforces-an-audience-check) Admin API 會檢查 Token 的 audience 與 scope，只有角色會得到 `401`。
* **取 Token 與呼叫 Admin API 必須用同一個網址**。audience 由 Keycloak 的對外網址產生，實測主機名稱不同就回 `401`，因此部署時要固定 `hostname`。不可用關閉檢查來解決。
* `fullScopeAllowed` 設為 `false`，再以 scope mapping 加入上表的角色。Token 才不會帶其他角色，而且這個開關[已棄用](https://www.keycloak.org/docs/26.8.4/upgrading/#full-scope-allowed-switch-on-clients-is-deprecated)。

`manage-users` 可以重設任何人的密碼，外洩等於失去整個 realm。Secret 由部署環境注入，不進 repo、不寫日誌。

## 三、帳號狀態

```mermaid
stateDiagram-v2
    [*] --> ACTIVE: 買家首次請求、員工開帳
    ACTIVE --> SUSPENDED: 停權（只限買家）
    SUSPENDED --> ACTIVE: 解封
    ACTIVE --> DISABLED: 停用（只限員工）
    DISABLED --> ACTIVE: 重新啟用
    ACTIVE --> DEACTIVATED: 買家註銷（P1）
    DEACTIVATED --> [*]
```

* 圖上沒有的轉換一律拒絕，回 `409 INVALID_STATUS_TRANSITION`。
* 要求轉到目前的狀態視為重複：回 `200` 與現況，不改版本，也不新增成功審計。
* 只有 `ACTIVE` 能使用受保護 API。停權或停用不刪除角色指派，解封後恢復原本權限。
* `DEACTIVATED` 是註銷的終態。去識別化不是另一個狀態，完成時填 `anonymized_at`；空值代表尚未完成。
* 停權買家不會動到訂單，`iam` 也不通知 `ordering`。

## 四、資料模型

### 4.1 ERD

```mermaid
erDiagram
    accounts ||--o{ account_roles : "被指派"
    roles ||--o{ account_roles : "指派給"
    roles ||--o{ role_permissions : "包含"
    permissions ||--o{ role_permissions : "屬於"
    scope_types ||--o{ roles : "限定範圍"
    sellers |o--o{ account_roles : "SELLER 範圍"
    accounts ||--o| keycloak_sync_tasks : "待同步"
    audit_logs ||--o| audit_client_info : "IP 與 UA"

    accounts {
        varchar_128 account_id PK "Keycloak sub"
        varchar_16 realm_type UK "BUYER 或 STAFF"
        varchar_24 status
        varchar_128 display_name "可空，顯示用快照"
        varchar_256 email "可空，顯示用快照"
        timestamptz anonymized_at "可空，只有 DEACTIVATED 能填"
        bigint version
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
        boolean is_system "不可經 API 修改"
        boolean allows_reserved UK "只有 SUPER_ADMIN 為 true"
        bigint version
        timestamptz created_at
        timestamptz updated_at
    }
    permissions {
        varchar_128 permission_code PK
        boolean is_reserved UK "保留權限"
        varchar_256 description
        timestamptz created_at
    }
    role_permissions {
        uuid role_id PK, FK
        varchar_128 permission_code PK, FK
        boolean allows_reserved FK "與 roles 相同"
        boolean is_reserved FK "與 permissions 相同"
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
        varchar_128 granted_by "帳號 ID 或 SYSTEM"
        timestamptz created_at
    }
    sellers {
        varchar_64 seller_id PK "既有，不變"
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
        timestamptz pending_since "可空，開始等待同步的時間"
        varchar_64 lease_owner
        timestamptz lease_until
        varchar_512 last_error
        timestamptz updated_at
    }
    keycloak_event_cursors {
        varchar_16 realm_type PK
        varchar_16 stream PK "USER 或 ADMIN"
        timestamptz pulled_until "可空，已拉取到的時間"
        timestamptz last_success_at "可空"
        varchar_64 lease_owner
        timestamptz lease_until
    }
    audit_logs {
        uuid audit_id PK "其餘既有欄位見 V2"
        varchar_16 source "新增：MERCATO 或 KEYCLOAK"
        varchar_64 source_event_key "新增：去重鍵"
        timestamptz occurred_at "新增：KEYCLOAK 必填"
    }
    audit_client_info {
        uuid audit_id PK, FK
        varchar_45 ip_address
        varchar_512 user_agent
        timestamptz purge_after
    }
```

型別 `varchar_128` 代表 `VARCHAR(128)`，其餘類推。時間欄位沿用 V2 的規則：沒有預設值，由應用層 `Clock` 傳入；唯一的例外是清除過期 IP，trigger 與清除 SQL 都用資料庫時間。`accounts` 與 `roles` 的 `version` 從 1 開始。完整的欄位與約束見[細部資料庫設計](../iam/db-schema.md)。

### 4.2 鍵與約束

以下組合已在 PostgreSQL 16.15 實測：跨 realm、範圍類型不符、賣家不存在、範圍漏填、空範圍重複指派，以及把保留權限放進其他角色，都被資料庫拒絕。

| 資料表 | 約束 | 用途 |
| ----- | ----- | ----- |
| `accounts` | `UNIQUE (account_id, realm_type)` | 供複合外鍵參照 |
| `accounts` | CHECK `realm_type` 為 `BUYER` 或 `STAFF` | |
| `accounts` | CHECK 狀態與 realm 的組合：`SUSPENDED`、`DEACTIVATED` 只給 `BUYER`；`DISABLED` 只給 `STAFF` | 擋下不合理的狀態 |
| `accounts` | CHECK `anonymized_at IS NULL OR status = 'DEACTIVATED'` | 只有註銷的帳號能標記已去識別化 |
| `roles` | `UNIQUE (role_id, realm_type, scope_type)` | 供複合外鍵參照 |
| `roles` | CHECK `allows_reserved = (role_code = 'SUPER_ADMIN')`，以及 `UNIQUE (role_id, allows_reserved)` | 只有 `SUPER_ADMIN` 能持有保留權限 |
| `permissions` | `UNIQUE (permission_code, is_reserved)` | 供複合外鍵參照 |
| `role_permissions` | FK `(role_id, allows_reserved)` → `roles`；FK `(permission_code, is_reserved)` → `permissions` | 兩個旗標不能填假值 |
| `role_permissions` | CHECK `NOT is_reserved OR allows_reserved` | 擋下把保留權限放進其他角色 |
| `account_roles` | FK `(account_id, realm_type)` → `accounts` | 與下一條合起來擋跨 realm 指派 |
| `account_roles` | FK `(role_id, realm_type, scope_type)` → `roles` | 同時擋範圍類型不符 |
| `account_roles` | CHECK `(scope_type = 'PLATFORM') = (scope_id IS NULL)` | `PLATFORM` 必空，其他類型必填；新增類型不用改 |
| `account_roles` | `seller_id` 為 `GENERATED ALWAYS AS (CASE WHEN scope_type = 'SELLER' THEN scope_id END) STORED`，並有 FK → `sellers` | 補回 `SELLER` 範圍的完整性 |
| `account_roles` | `UNIQUE NULLS NOT DISTINCT (account_id, role_id, scope_id)` | 空值也視為相同，擋下重複指派（[PostgreSQL 15 起支援](https://www.postgresql.org/docs/18/sql-createtable.html)） |
| `accounts`、`roles` | CHECK `version >= 1`；`roles.realm_type` 為 `BUYER` 或 `STAFF` | |
| `keycloak_sync_tasks` | CHECK `(requested_version > synced_version) = (pending_since IS NOT NULL)` | 待同步時一定有起算時間，已同步時一定為空 |
| `keycloak_sync_tasks` | CHECK `synced_version >= 0 AND requested_version >= synced_version`、`attempt_count >= 0` | |
| `keycloak_sync_tasks`、`keycloak_event_cursors` | CHECK `lease_owner` 與 `lease_until` 同時有值或同時為空 | |
| `keycloak_event_cursors` | CHECK `realm_type` 為 `BUYER` 或 `STAFF`，`stream` 為 `USER` 或 `ADMIN` | |
| `audit_logs` | CHECK `outcome` 增加 `FAILED` | |
| `audit_logs` | CHECK `source` 為 `MERCATO` 或 `KEYCLOAK` | |
| `audit_logs` | CHECK `KEYCLOAK` 時 `source_event_key` 與 `occurred_at` 都要有值，`MERCATO` 時都為空 | `AUDIT_EVENT_GAP` 的 `source` 填 `KEYCLOAK` |

* 外鍵都不設 `ON DELETE CASCADE` 或 `ON UPDATE CASCADE`。
* 範圍類型 P0 種子為 `PLATFORM`、`SELLER`。日後新增 `WAREHOUSE` 只要加一列，已實測不必改表；倉庫在別的 Schema，本來就不建外鍵。
* `email` 不設唯一。唯一性由 Keycloak 保證，這裡只是快照，買家改 Email 後可能過期，不可用來識別帳號。
* `is_reserved` 只能由 migration 設定，沒有 API 可改。已被其他角色使用的權限點無法直接改成保留，外鍵會擋下，必須先從那些角色移除。

### 4.3 索引

| 索引 | 用途 |
| ----- | ----- |
| `accounts` 主鍵、`account_roles` 的唯一約束（`account_id` 在最前） | 每次請求授權 |
| `account_roles (role_id, account_id)` | 計算 `SUPER_ADMIN` 人數 |
| `accounts (realm_type, status, created_at DESC, account_id DESC)` | 後台清單，指定 realm 與狀態 |
| `accounts (realm_type, created_at DESC, account_id DESC)` | 後台清單，只指定 realm（必填） |
| `accounts (lower(email))` | 後台依 Email 完整比對 |
| `keycloak_sync_tasks (next_attempt_at)`，條件為 `requested_version > synced_version` | 撈待同步工作、計算最舊的 `pending_since` |
| `audit_logs ((COALESCE(occurred_at, created_at)) DESC, audit_id DESC)` | 審計清單的時間篩選、排序與游標分頁 |
| `audit_logs (source, source_event_key)`，唯一，條件為 `source_event_key IS NOT NULL` | Keycloak 事件去重 |
| `audit_client_info (purge_after)` | 清除過期的 IP |

### 4.4 由 V2 演進

V2 不修改，從 V3 起新增：

1. 建立新表與種子：範圍類型、P0 權限點（含保留標記）、`SUPER_ADMIN`、`OPS_ADMIN`、`BUYER` 及其權限。三個角色的範圍類型都是 `PLATFORM`。另建立 `keycloak_event_cursors` 的四列，`pulled_until` 與 `last_success_at` 留空。
2. `users_profile` 不複製到 `accounts`。程式從未寫入，正常是 0 筆；migration 先檢查，有任何資料就中止，由人處理。
3. 擴充 `audit_logs`。它的 trigger 會擋 `UPDATE`，**不能回填舊資料**：`source` 用 `DEFAULT 'MERCATO'` 新增；`occurred_at` 保持可空，讀取時的排序、篩選與游標都用 `COALESCE(occurred_at, created_at)`，再比 `audit_id`。
4. 下一個版本確認沒有舊實例後，才以獨立 migration 刪除 `users_profile`。

## 五、關鍵流程

### 5.1 每次請求授權

```mermaid
sequenceDiagram
    autonumber
    participant C as 呼叫端
    participant S as 授權檢查
    participant K as Keycloak JWKS
    participant D as mercato_iam
    participant H as Controller

    C->>S: 受保護 API 與 Bearer Token
    S->>K: 取得金鑰（有快取）
    alt 沒有金鑰可驗證
        S-->>C: 503 SERVICE_UNAVAILABLE
    else 簽章、iss、aud 或期限不符
        S-->>C: 401 UNAUTHENTICATED
    end
    S->>S: 檢查路徑與 realm 相符
    opt 跨 realm，或買家 email_verified 不是 true
        S-->>C: 403 FORBIDDEN
    end
    S->>D: 一次查詢：狀態、權限點、範圍
    opt 資料庫故障或逾時
        S-->>C: 503 SERVICE_UNAVAILABLE
    end
    alt 沒有資料列，且是員工
        S-->>C: 403 FORBIDDEN（不自動建檔）
    else 沒有資料列，且是買家
        S->>D: 一個交易寫入 accounts、BUYER 指派與審計（衝突則略過）
        S->>D: 重新查詢
    end
    alt 狀態不是 ACTIVE
        S-->>C: 403 ACCOUNT_NOT_ACTIVE
    else 沒有所需權限點
        S-->>C: 403 FORBIDDEN
    else 通過
        S->>H: 帶入帳號與權限快照
        H-->>C: 正常回應
    end
```

查詢：

```sql
SELECT a.status, ar.scope_type, ar.scope_id, rp.permission_code
FROM mercato_iam.accounts a
LEFT JOIN mercato_iam.account_roles ar ON ar.account_id = a.account_id
LEFT JOIN mercato_iam.role_permissions rp ON rp.role_id = ar.role_id
WHERE a.account_id = :sub AND a.realm_type = :realmType;
```

* **一次請求只查一次**：路徑規則、`@PreAuthorize` 與 `ActorContext` 共用同一份快照。查詢必須走主庫，不可用讀取副本。
* **公開路徑不查**：即使帶著被停權的 Token，瀏覽商品仍可使用。
* **撤權的生效點是狀態或角色異動的 commit**：commit 後才開始查詢的請求一定被拒；已經通過檢查的進行中請求可能完成。
* **買家建檔**：`accounts` 與 `account_roles` 都用 `INSERT ... ON CONFLICT DO NOTHING`。併發的第二個請求會等第一個交易結束，再查一次就看到結果。只在 `accounts` 沒有資料列時建檔；列已存在但沒有角色時不補，避免把撤掉的角色加回來。
* **例外對應**：`ACCOUNT_NOT_ACTIVE` 要走授權失敗（403），不可在 JWT 轉換階段丟出認證例外，否則現有的 [`MercatoAuthenticationEntryPoint`](../../mercato-core/modules/iam/src/main/java/io/github/joe830507/mercato/iam/internal/security/MercatoAuthenticationEntryPoint.java) 會回 401。資料庫例外要轉成 503，不可落到 401、403 或 500。
* **P0 不加快取**。單次查核 p95 目標是 5 毫秒；壓測後仍超標，或授權查詢佔資料庫負載的主要部分時再考慮，條件見 [ADR-0009](../adr/ADR-0009-immediate-revocation-and-keycloak-sync.md)。

### 5.2 停權與 Keycloak 同步

```mermaid
sequenceDiagram
    autonumber
    participant A as 管理員
    participant M as IAM 管理服務
    participant D as mercato_iam
    participant W as 同步 worker
    participant K as Keycloak Admin API

    A->>M: 停權，附 reason
    rect rgb(235, 245, 255)
        Note over M,D: 一個資料庫交易
        M->>D: 鎖定帳號列，檢查狀態
        M->>D: 更新狀態，version 加 1
        M->>D: 寫入成功審計
        M->>D: 待同步工作 requested_version 加 1，標記要登出，pending_since 為空才填現在時間
    end
    M-->>A: 200，keycloakSync 為 PENDING
    Note over M,K: 從 commit 起，新請求已被 5.1 擋下

    W->>D: 短交易：認領工作，設定租約，記下版本 V
    W->>D: 讀取帳號目前狀態（不持鎖）
    W->>K: 停用使用者
    W->>K: 登出全部 Session
    alt 全部成功
        W->>D: 短交易：確認租約，synced_version 設為 V，沒有新異動才清空 pending_since
    else 逾時或錯誤
        W->>D: 短交易：記錄錯誤，排定下次重試
        Note over W,D: 不放棄重試，超過門檻就告警
    else 途中當機
        Note over W,D: 租約到期後由其他實例接手
    end
    opt 處理期間又有異動，requested_version 大於 V
        W->>D: 再次認領，依最新狀態重做
    end
```

**待同步工作在狀態異動的同一個交易寫入**，不是呼叫失敗後才入列。若先 commit 再呼叫、失敗才排入重試，程式在 commit 後當機就不會留下任何紀錄，撤銷會永久漏掉。同一交易寫入時，只要停權成功，工作就一定存在。API 因此不等 Keycloak 就回應，由 worker 立即處理。

**為什麼不用既有 Outbox**。對照 [`OutboxRelay`](../../mercato-core/libs/outbox-core/src/main/java/io/github/joe830507/mercato/libs/outbox/OutboxRelay.java) 後，改用專用的 `keycloak_sync_tasks`：

| Outbox 現有行為 | 用在 Keycloak HTTP 的後果 |
| ----- | ----- |
| 單一排程執行緒依序處理所有 topic，一輪最多 50 筆 | Keycloak 逾時會拖慢庫存與訂單事件 |
| 消費者整段包在 `REQUIRES_NEW` 交易內（[`InProcessEventPublisher`](../../mercato-core/libs/outbox-core/src/main/java/io/github/joe830507/mercato/libs/outbox/InProcessEventPublisher.java)） | HTTP 期間一直占用資料庫連線與交易 |
| 首次加 5 次重試後轉 `FAILED`，退避合計約 31 秒 | Keycloak 停機幾分鐘，停權就要靠人工重送 |
| `FAILED` 會擋住同一個 `partition_key` | 同一帳號之後的解封或再停權也送不出去 |

待同步工作每個帳號一列，記錄「需要同步到第幾版」，不是動作佇列，因此：

* 處理時一律讀資料庫當下的狀態，停權與解封快速交錯，最後都會收斂到最新狀態。
* 任何狀態異動都同時設定 `logout_requested`。標記會保留到完成該版本為止，所以「停權後立刻解封」仍會登出舊 Session。

worker 規則：

1. 認領用 `FOR UPDATE SKIP LOCKED` 加租約。單次 HTTP 逾時 5 秒、整筆上限 20 秒、租約 60 秒，租約必須大於整筆上限。
2. 狀態不是 `ACTIVE`：**先停用，再登出**。只停用不夠：實測停用後 Session 仍在，重新啟用後舊的 Refresh Token 又能換發。
3. 狀態是 `ACTIVE`：先查目前的 `enabled`，**不同才更新**。實測對已啟用的帳號再送 `enabled=true`，會清掉暴力破解鎖定。接著依標記登出、解鎖、寄設定信。設定信只限員工；買家的工作若有這個標記，寫 `ERROR` 後略過，不重試。
4. 完成時驗證 `lease_owner`。驗證失敗代表別人已接手，而自己較晚的 HTTP 可能蓋掉結果，因此把 `requested_version` 加 1 再同步一次，並以 `COALESCE(pending_since, 現在時間)` 補上起算時間。
5. 完成時只有 `requested_version` 仍等於 V 才清除標記與 `pending_since`；已有新異動就都保留。重做時設定信可能寄兩次，屬可接受。
6. 重試間隔從 1 秒起每次加倍，上限 30 秒，實際等待取其 50% 至 100% 的隨機值，避免 Keycloak 恢復時所有工作同時湧入。不設次數上限，也沒有 `FAILED`。新的異動會把 `next_attempt_at` 改成現在並歸零次數。`pending_since` 不因重試或新的異動而改變。
7. 最舊的待同步工作超過 2 分鐘發 Warning，超過 5 分鐘發 Critical，都從 `pending_since` 起算；帳號詳情的 `keycloakSync` 也以它判斷是否為 `DELAYED`。不以失敗次數告警，短暫重啟就會誤報。Keycloak 回 4xx（`408`、`429` 除外）代表設定或資料不一致，例如 secret 錯誤回 `401`，立即寫 `ERROR`，並照常重試。
8. 使用自己的執行緒，不可加進預設的 `@Scheduled` 排程器，否則同樣會卡住 Outbox。

同步失敗只影響「還能不能登入或換發 Token」；帳號換到新的 Access Token 也過不了 5.1。正常情況 commit 後 2 秒內完成。**5 分鐘是告警門檻，不是保證**：Keycloak 停機更久時無法完成撤銷，但會持續重試，恢復後約 30 秒內開始補上；期間 API 仍即時阻擋。

**已知限制**：請求逾時後，Keycloak 仍可能稍後才執行它。若晚於下一次成功的同步，Keycloak 的啟用狀態會與資料庫不同，直到該帳號下次同步。API 仍依資料庫判斷，不會因此放行。

### 5.3 兩位 SUPER_ADMIN 互相停用

```mermaid
sequenceDiagram
    autonumber
    participant A as 管理員 A
    participant B as 管理員 B
    participant T1 as 交易 1
    participant T2 as 交易 2
    participant D as mercato_iam

    par 同時送出
        A->>T1: 停用 B
    and
        B->>T2: 停用 A
    end
    T1->>D: FOR UPDATE 鎖 SUPER_ADMIN 角色列
    D-->>T1: 取得
    T2->>D: FOR UPDATE 鎖 SUPER_ADMIN 角色列
    Note over T2,D: 等待交易 1
    T1->>D: 扣除 B 後還有幾位 ACTIVE
    D-->>T1: 1 位（A）
    T1->>D: 停用 B，寫審計與待同步工作，COMMIT
    T1-->>A: 200
    D-->>T2: 取得鎖
    T2->>D: 扣除 A 後還有幾位 ACTIVE
    D-->>T2: 0 位（B 已停用）
    T2->>D: ROLLBACK
    T2->>D: 獨立交易寫入 DENIED 審計
    T2-->>B: 409 LAST_SUPER_ADMIN
```

* **適用範圍**：員工帳號的停用、啟用、開帳，所有員工角色的指派與移除，角色權限修改，以及 Bootstrap。這些操作很少，共用一把鎖比逐一判斷更不容易漏。買家停權與解除停權使用同一個取鎖入口，但只鎖帳號列，不取這把鎖；下方的等鎖上限與「取得鎖後再確認操作者」同樣適用。
* **鎖順序**：`SUPER_ADMIN` 角色列 → 其他角色列（依 `role_id`）→ 帳號列（依 `account_id`）→ `account_roles` → 審計與待同步工作。
* **等鎖有上限**：取鎖前以 `SET LOCAL lock_timeout` 設定，交易中每次等鎖最多 3 秒。逾時就回滾整筆交易並回 `503 SERVICE_UNAVAILABLE`，不寫 `DENIED` 審計，因為操作並沒有被拒絕；可以直接重試。
* **計數必須在取得鎖之後才查**，隔離等級維持 `READ COMMITTED`。已用兩個併發連線實測，只有一邊成功。
* **取得鎖後再確認操作者自己仍是 `ACTIVE` 且有權限**。帳號已不是 `ACTIVE` 回 `403 ACCOUNT_NOT_ACTIVE`，仍是 `ACTIVE` 但失去權限回 `403 FORBIDDEN`；兩者都以該操作的 `action` 寫 `DENIED` 審計。有三位管理員時，A 停用 B 後，B 已在等鎖的請求仍能停用 C；只算人數擋不住這種情況。檢查順序為先最後一位、再操作者。
* 如果 B 的請求在交易 1 commit 之後才開始，會在 5.1 就得到 `403 ACCOUNT_NOT_ACTIVE`。測試應接受兩種結果，不變的是至少留下一位 `ACTIVE`。
* `SUPER_ADMIN` 與 `BUYER` 是系統角色（`is_system`），權限不可經 API 修改。
* 任何人都不能改自己的角色指派，也不能改自己持有的角色的權限；不區分是否為提權，一律回 `403 SELF_ROLE_CHANGE_FORBIDDEN`。這項檢查先於取鎖，也先於最後一位管理員的檢查。停用自己是允許的，但最後一位會得到 `409 LAST_SUPER_ADMIN`。

### 5.4 員工開帳

```mermaid
sequenceDiagram
    autonumber
    participant A as SUPER_ADMIN
    participant M as IAM 管理服務
    participant K as Keycloak（staff）
    participant D as mercato_iam
    participant W as 同步 worker
    participant E as 員工信箱

    A->>M: 開帳：email、姓名、角色、reason
    M->>D: 檢查角色與範圍（不開長交易）
    M->>K: 建立 enabled=false 的使用者
    Note over M,K: requiredActions 為 UPDATE_PASSWORD 與 CONFIGURE_TOTP
    alt 建立成功
        K-->>M: 201，取得 sub
    else 409 Email 已存在
        M->>K: 以 email 精確查詢
        alt 已停用、沒有任何憑證，且沒有 accounts 列
            Note over M: 前次中斷的殘留，沿用它的 sub
        else 其他情況
            M-->>A: 409 ACCOUNT_ALREADY_EXISTS
        end
    else Keycloak 無法使用
        M-->>A: 503，沒有寫入任何資料
    end
    rect rgb(235, 245, 255)
        Note over M,D: 一個資料庫交易，先取 5.3 的鎖
        M->>D: 寫入帳號（ACTIVE）、角色、審計
        M->>D: 寫入待同步工作，標記要寄設定信
    end
    alt 交易失敗
        M-->>A: 錯誤，殘留的停用帳號等下次重試沿用
    else 成功
        M-->>A: 201，keycloakSync 為 PENDING
    end
    W->>K: 啟用帳號
    W->>K: execute-actions-email
    K->>E: 設定密碼與綁定 TOTP 的連結
```

* 順序不能對調：實測停用中的帳號呼叫 `execute-actions-email` 會回 `400 User is disabled`，所以必須先啟用再寄信。啟用當下帳號沒有密碼，無法登入。
* 殘留的停用帳號沒有 `accounts` 列，不具任何權限，可以留著等下次開帳沿用。
* 不可改成「刪掉殘留再重建」：另一位管理員可能剛建立它、正要寫入資料庫。
* 兩位管理員同時開同一個 Email 時，後寫入的一方違反 `accounts` 主鍵，回 `409 ACCOUNT_ALREADY_EXISTS`。
* 設定連結 1 小時有效（寄信時帶 `lifespan=3600`）。過期用「重寄設定信」API。
* **只有用過的那一封會失效**（實測再開回 `400`）。重寄或用另一封完成設定都不會讓它失效，舊連結在到期前仍可重設密碼並加綁 TOTP。懷疑信件外流時停用帳號直到連結過期。這是 Keycloak 的限制，上線前會處理。
* 重寄前由 worker 先查 Keycloak 上的憑證：密碼與 TOTP 都有就不寄，直接視為完成；只缺一項就只要求補那一項，避免已設定好的憑證被要求重設。API 不等查詢結果，一律回 `202`。因此前端可以對所有 `ACTIVE` 的員工顯示「重寄設定信」，不必先知道是否已完成設定。
* 姓名只存在 `mercato_iam`，不送 Keycloak。staff realm 的 `firstName`、`lastName` 因此設為選填、使用者不可見；若維持預設的必填，沒有姓名的員工登入會被擋下（實測回 `Account is not fully set up`）。
* 強制 TOTP 不能只靠設定信：staff realm 的 Browser flow 要把 OTP 設為 `REQUIRED`，沒有綁定的人登入時會被要求綁定（[官方說明](https://www.keycloak.org/docs/26.8.4/server_admin/#_authentication-flows)）。

### 5.5 Bootstrap

以一次性指令執行，Email 由環境變數傳入，完成後即結束，不隨應用程式啟動自動執行：

1. 已有任何 `SUPER_ADMIN` 指派就直接成功結束。
2. 依 5.4 建立或沿用停用的 Keycloak 使用者。
3. 在一個交易內取得 5.3 的鎖，**再檢查一次**有沒有 `SUPER_ADMIN`；沒有才寫入帳號、角色、審計（操作者 `SYSTEM`）與待同步工作。
4. 由執行中的應用程式同步並寄出設定信。

同時執行時只有一個會寫入。若兩邊用不同 Email，另一個只會留下沒有權限的停用帳號。

Email 已屬於其他員工時（不是可沿用的停用使用者），以非 0 結束，不改動該帳號。審計的 `action` 與開帳相同，用 `STAFF_ACCOUNT_CREATE`。

### 5.6 登出與改密碼

| 動作 | 做法 |
| ----- | ----- |
| 登出目前裝置 | 瀏覽器走 Keycloak 的 [RP-Initiated Logout](https://www.keycloak.org/docs/26.8.4/server_admin/#_oidc-logout)，mercato 不提供 API |
| 登出所有裝置 | `POST /api/v1/me/sessions/revoke-all`，寫審計與待同步工作（標記登出） |
| 改密碼 | 以 `kc_action=UPDATE_PASSWORD` 導向 Keycloak 頁面。完成後保留目前裝置，登出其他裝置 |
| 忘記密碼 | Keycloak 頁面。與改密碼同一條規則：登出其他裝置，執行重設的瀏覽器若已登入，可以保留 |
| 買家自行啟用 MFA | 以 `kc_action=CONFIGURE_TOTP` 導向 Keycloak 頁面，實測下次登入即要求驗證碼 |

改密碼與忘記密碼都要靠 theme 固定送出 `logout-sessions=on`，見 [5.7](#57-p0-的畫面範圍)與 [D7](#十需求差異與決定)。

Access Token 效期設為 **270 秒**，加上 30 秒容許誤差，從 Session 失效起最長 5 分鐘後完全無法使用。

**忘記密碼時哪些舊 Session 會保留**。裝置 A、B 都已登入時，實測如下：

| 送出忘記密碼 | 開啟信件連結 | A 的舊 Session | B 的舊 Session |
| ----- | ----- | :-----: | :-----: |
| 全新瀏覽器 | 同一個瀏覽器 | 失效 | 失效 |
| 全新瀏覽器 | A | 失效 | 失效 |
| A，直接開啟忘記密碼網址 | A | 失效 | 失效 |
| A，從「請重新驗證」頁 | 全新瀏覽器 | 失效 | 失效 |
| **A，從「請重新驗證」頁** | **A** | **仍有效** | 失效 |
| **A，送出後又用舊密碼登入** | **A** | **仍有效** | 失效 |

Refresh Token 與所屬的 Session 同時失效或保留。

接受保留，不另外處理：

* 舊 Session 只有在**同一個瀏覽器**完成重設時才會留下，而完成重設的人必須先拿到信箱裡的連結。
* 連結在別的瀏覽器開啟時，A 會失效。因此帳號遭他人登入時，本人在自己的裝置重設，就能登出對方。
* 在 A 完成重設不保證一定保留 A 的舊 Session（見表中第 2、3 列），測試依表中結果判斷。

### 5.7 P0 的畫面範圍

P0 使用 Keycloak 頁面加後端 API，不做自製 SPA。Keycloak theme 只改三處，買家與員工 realm 共用：

| 頁面 | 修改 | 原因 |
| ----- | ----- | ----- |
| 設定新密碼 | 拿掉「登出其他裝置」選項，改為隱藏欄位固定送出 `logout-sessions=on` | 26.8.4 預設不勾選，不改就不會登出其他裝置（D7） |
| 登入 | 固定顯示「連續輸入錯誤會暫時鎖定 15 分鐘」 | Keycloak 對鎖定與密碼錯誤顯示相同訊息（D3） |
| 登入（只限買家） | 固定顯示「註冊還沒完成？請用『忘記密碼』重新收信，並依信件完成驗證與密碼設定」 | 未完成註冊的人登入只會看到帳號或密碼錯誤（D21） |

提示一律固定顯示，不可依帳號狀態改變，否則會洩漏帳號是否存在。

**買家註冊**（D21，以下路徑都已實測）：

1. 只填 Email，沒有姓名與密碼欄位。Keycloak 寄出驗證信。
2. 驗證信連結 24 小時內有效。點開後設定密碼。同一個瀏覽器會直接登入；換裝置點信也能完成，但要再自行登入。
3. 首次呼叫受保護 API 時建檔，見 [5.1](#51-每次請求授權)。此時 Token 已有 `sub`、`email_verified=true` 與 `mercato-buyer` 的 audience，建檔前提成立。

中途離開時都從「忘記密碼」繼續：

* **還沒驗證 Email**：會收到兩封信。先開重設密碼信，Keycloak 再寄出驗證信，點驗證信後才能設定密碼。
* **已驗證但還沒設密碼**：只需要重設密碼信。

重設密碼信的連結維持 5 分鐘有效。帳號鎖定期間也能重設密碼，實測完成後鎖定立即解除。

**後台管理在 P0 只有 API**：

* 用支援 Authorization Code + PKCE 的 API 工具登入 staff realm（client 為 `mercato-admin`，含 TOTP），再帶 Bearer Token 呼叫 7.2 的 API。Redirect URI 只用本機位址，不可用第三方網站接收授權碼，也不可改用密碼換 Token（D19）。Token 5 分鐘到期，由工具換發。
* **停用 `SUPER_ADMIN` 或移除其角色**沒有確認畫面，改用兩道提示。操作手冊要求事前請另一位 `SUPER_ADMIN` 實際登入並呼叫 `GET /api/v1/admin/me` 成功；API 成功時在回應的 `warnings` 帶 `CHECK_REMAINING_SUPER_ADMIN_LOGIN`，提醒立即確認。後者只是提醒，不會阻擋操作；真的沒有人能登入時依 D14 復原。P1 的畫面再改成送出前確認。

## 六、審計

寫入規則沿用現況：成功與業務同一個交易，被拒用獨立交易。與 PRD 的差距：

| PRD 要求 | 現有欄位或行為 | 處理 |
| ----- | ----- | ----- |
| `target_type`、`target_id` | `resource_type`、`resource_id` | 沿用現有名稱 |
| 結果含 `FAILED` | 只有 `SUCCESS`、`DENIED` | 放寬 CHECK，`AuditOutcome` 增加 `FAILED`，用於登入失敗等「試了但沒成功」的事件 |
| `actor_ip`、`user_agent` | 沒有 | 放在 `audit_client_info`，理由見下 |
| `traceparent` | `trace_id` | 沿用；`trace_id` 已足夠查追蹤 |
| 發生時間 | `created_at` 是寫入時間 | 拉取的事件另填 `occurred_at` |
| 敏感資料守衛 | 只移除 NUL 並裁切長度 | 改為欄位白名單，並剔除敏感鍵名、遮蔽文字中的憑證，規則見下方「敏感資料」 |
| 後台被拒都要記錄 | 目前所有 403 都寫，含買家路徑 | `/api/v1/admin/**` 的 `403`、`404`、`409` 都寫審計；買家路徑寫日誌與指標，避免被停權的 Token 灌爆審計表 |

* **`before_state`、`after_state` 白名單**：`status`、`roleCode`、`scopeType`、`scopeId`、`permissionCodes`、`version`。不放 Email、姓名。`resource_type` 為 `product`、`sku`、`category` 時改用[商品目錄設計 8.1](catalog-search.md#81-審計新增) 各自的白名單。登入、登出等沒有異動資料的事件，兩欄都為空。`reason` 由人輸入，API 文件要註明不可填個資，P1 的畫面也要提示。
* **訂單後台審計**：`resource_type` 為 `order` 時，前後狀態只保留 `status`、`version`、`carrier`、`trackingNumber`。`metadata` 記錄 `orderNo`，拒絕時另記 `code`、`currentStatus`。只有取消操作填寫 `reason`。買家確認收貨只記狀態歷程，詳見[訂單設計 10.2](ordering.md#102-審計)。
* **敏感資料**：審計寫入後無法刪改，所以在寫入前處理。每命中一處就遞增 `mercato_iam_sensitive_field_blocked_total`，並寫一筆只含欄位名的 `ERROR`；其餘內容照常寫入。

  | 位置 | 規則 |
  | ----- | ----- |
  | 鍵名（各層都檢查） | 轉小寫並去掉符號後，含 `password`、`token`、`secret`、`cookie`、`authorization`、`totp`、`otpcode`、`recoverycode`、`cardnumber`、`cvv`、`cvc` 就剔除該欄 |
  | `reason` | 遮蔽 JWT、`Bearer` 或 `Basic` 後面的內容、「敏感鍵名=值」與「敏感鍵名：值」（半形與全形都算），以及通過 Luhn 檢查的 13 至 19 位卡號（可用空格或連字號分隔） |
  | `resource_id`、`metadata` 與前後狀態的文字值 | 只遮蔽 JWT 與 `Bearer` 後面的內容，不查卡號，避免誤傷各種編號 |

  * 遮蔽處改為 `[REDACTED]`，並且先遮蔽再裁切長度，否則被切斷的憑證會認不出來。
  * **限制**：一般文句中的密碼或復原碼（例如「密碼是 abc123」）無法可靠辨識，只能靠畫面與 API 說明提醒不要填寫。反過來，`Basic` 後面若只是一般英文單字，也會被遮蔽。
* **控制字元**：所有文字欄位都移除。`reason` 的換行與 Tab 先改成空白；`metadata` 只移除 NUL。
* **IP 與 User-Agent 分表**：`audit_logs` 永遠不能刪改，個資一旦寫入就無法到期清除。分表後審計主體保持不可變，過期只刪個資。該表的 trigger 擋 `UPDATE`、`TRUNCATE`，以及 `purge_after` 之前的 `DELETE`。`purge_after` 為寫入後 180 天，由每日排程清除。清除使用自己的執行緒並分批刪除，每批一個短交易，不影響 Outbox 發送。
* **操作者**（mercato 自己的操作）：`actor_role` 填主要角色代碼，有 `SUPER_ADMIN` 就填它，否則取字母順序第一個；全部角色放 `metadata.actorRoles`。系統操作三個 `actor_*` 欄位都填 `SYSTEM`。舊紀錄的 `ADMIN`、`OPERATOR` 保持原樣。
* **`action` 名稱**：沿用 `OUTBOX_EVENT_REPLAY` 的寫法。業務檢查被拒時使用同一個名稱，以 `outcome` 區分；沒有權限點、還沒進入操作就被擋下的，維持現有的 `HTTP_ACCESS_DENIED`。後台查詢的資源或網址不存在（404）用 `HTTP_NOT_FOUND`；狀態異動等操作的對象不存在，仍用該操作的 `action`。

  | 操作 | `action` |
  | ----- | ----- |
  | 開帳 | `STAFF_ACCOUNT_CREATE` |
  | 買家首次請求自動建檔 | `BUYER_ACCOUNT_CREATE` |
  | 員工匯入（過渡步驟 3） | `STAFF_ACCOUNT_IMPORT` |
  | 重寄設定信 | `SETUP_EMAIL_RESEND` |
  | 停用、啟用員工 | `ACCOUNT_DISABLE`、`ACCOUNT_ENABLE` |
  | 停權、解封買家 | `ACCOUNT_SUSPEND`、`ACCOUNT_UNSUSPEND` |
  | 解除鎖定 | `ACCOUNT_UNLOCK` |
  | 登出所有裝置 | `SESSIONS_REVOKE_ALL` |
  | 指派、移除角色 | `ROLE_ASSIGN`、`ROLE_REVOKE` |
  | 建立角色、修改角色權限 | `ROLE_CREATE`、`ROLE_PERMISSIONS_REPLACE` |

* **開帳的 `resource_id`**：成功時填新帳號的 ID。Email 已存在而回 `409` 時，寫 `DENIED` 並填既有使用者的 ID，查不到 ID 時填 `unknown`；不放 Email。
* **建立角色的 `resource_id`**：被拒時角色還不存在，填 `roleCode`；成功時填 `roleId`。
* **查詢**：排序、`from`（含）／`to`（不含）篩選與游標都用同一個時間 `COALESCE(occurred_at, created_at)`，由新到舊，同時間再比 `audit_id`。`before_state`、`after_state`、`metadata` 以 JSON 物件回傳，不是字串；IP 與 User-Agent 不經 API 提供。

### 登入類事件

登入、改密碼、MFA 異動都發生在 Keycloak。P0 每 30 秒拉取一次事件寫入 `audit_logs`，去重、游標、保留期與漏拉偵測見 [ADR-0010](../adr/ADR-0010-login-event-auditing.md)。事件對應：

| Keycloak 事件 | 審計 `action` | 結果 |
| ----- | ----- | ----- |
| `REGISTER` | `REGISTER` | `SUCCESS` |
| `LOGIN` | `LOGIN` | `SUCCESS` |
| `LOGIN_ERROR`，有 `userId` | `LOGIN` | `FAILED`，`metadata.error` 放錯誤代碼 |
| `LOGIN_ERROR`，沒有 `userId` | 不寫審計 | 只寫日誌與指標，見 [D12](#十需求差異與決定) |
| `USER_DISABLED_BY_TEMPORARY_LOCKOUT` | `ACCOUNT_LOCKED` | `SUCCESS`，操作者 `SYSTEM` |
| `LOGOUT` | `LOGOUT` | `SUCCESS` |
| `UPDATE_CREDENTIAL`、`REMOVE_CREDENTIAL` | 依 `credential_type` 為 `PASSWORD_CHANGED`、`MFA_CHANGED`、`MFA_REMOVED` | `SUCCESS` |
| `SEND_RESET_PASSWORD` | `PASSWORD_RESET_REQUESTED` | `SUCCESS` |
| 全部管理事件（Admin Console 或服務帳號的異動） | `KEYCLOAK_ADMIN_CHANGE` | `SUCCESS` |
| 無對應事件，由拉取程式產生的缺口紀錄 | `AUDIT_EVENT_GAP` | `FAILED`，`metadata.gapFrom`、`gapTo` 放缺口起訖 |

* 不收 `UPDATE_PASSWORD`、`UPDATE_TOTP`、`REMOVE_TOTP`：已標記為棄用，會與新事件重複。
* `details.username` 是使用者輸入的原文，可能是 Email，甚至是誤填的密碼，一律丟棄。
* **首次設定密碼與之後改密碼，單看事件無法區分**。實測註冊、忘記密碼與改密碼都送出內容相同的 `UPDATE_CREDENTIAL`，因此一律記為 `PASSWORD_CHANGED`。
  * 該帳號已有 `REGISTER`、之前沒有 `PASSWORD_CHANGED` 時，加上 `metadata.initialCredential=true`。名稱不用 `initialPassword`，否則會命中敏感鍵名而被剔除。
  * 這是推定值。事件漏拉、較晚到達，或管理員先代設密碼時都可能標錯；開始拉取前就註冊的帳號也不會標示。只供查閱，不可用來觸發任何動作。

**欄位來源**。`audit_logs` 的下列欄位都是 `NOT NULL`，Keycloak 事件依此填寫：

| 情況 | `actor_id` | `actor_role` | `actor_realm` | `resource_type`／`resource_id` |
| ----- | ----- | ----- | ----- | ----- |
| 使用者事件，有 `accounts` 列 | 事件的 `userId` | 拉取當下的主要角色 | 拉取的 realm 名稱 | `account`／`userId` |
| 使用者事件，沒有 `accounts` 列（例如尚未使用 API 的買家） | 事件的 `userId` | `NONE` | 拉取的 realm 名稱 | `account`／`userId` |
| 鎖定事件 | `SYSTEM` | `SYSTEM` | `SYSTEM` | `account`／被鎖定的 `userId` |
| 管理事件，操作者是人 | `authDetails.userId` | `KEYCLOAK_ADMIN` | `authDetails.realmId` 等於事件的 `realmId` 時填拉取的 realm 名稱，否則填 `master` | 見下 |
| 管理事件，操作者是同步 client | `SYSTEM` | `SYSTEM` | `SYSTEM` | 見下 |
| `AUDIT_EVENT_GAP` | `SYSTEM` | `SYSTEM` | `SYSTEM` | `keycloak_event_stream`／`<realm 名稱>:<USER 或 ADMIN>` |

* **管理事件的對象**：`resourcePath` 含 `users/<id>` 時填 `account` 與該 ID。其他填 `keycloak_` 加小寫的 `resourceType`，ID 取路徑第二段；實測修改 realm 設定的事件沒有 `resourcePath`，改填 realm 名稱；路徑只有一段時（例如 `logout-all`）也填 realm 名稱。修改使用者欄位設定（`USER_PROFILE`）的路徑是 `users/profile`，不是帳號，填 `keycloak_user_profile` 與 realm 名稱。`metadata` 保留 `operationType` 與 `resourcePath`。
* **同步 client 的判斷**：比對 `authDetails.userId` 與它自己 Token 的 `sub`。因此開啟拉取時，兩個 realm 的同步 client Secret 也必填；少了它會把系統操作誤記成人，而且無法更正。這些事件也要保存，Secret 外洩時才看得到異常操作；對應的業務審計仍由管理服務寫入。
* **`correlation_id`**：填 `kc_<事件 ID>`，`source_event_key` 填同一個值。缺口紀錄兩欄都填 `gap:<realm 名稱>:<USER 或 ADMIN>:<缺口起點毫秒>`，重做時不會重複。`trace_id` 為空。
* **`metadata.realm`** 一律填拉取的 realm 名稱，操作者是 `SYSTEM` 時才查得到來源。
* **註冊、登入失敗與要求重設密碼** 的 `actor_id` 只是對方宣稱的帳號，沒有經過驗證，另填 `metadata.actorVerified=false`。
* `occurred_at` 取事件的 `time`，缺口紀錄取缺口起點。`reason` 為空。`audit_client_info` 只有 IP；Keycloak 事件不含 User-Agent。
* 該有的 ID 若缺少，填 `unknown` 並寫 `ERROR`，不可丟棄整筆事件。事件本身沒有 ID 時，去重鍵改用整筆內容的雜湊，否則不同事件會被當成同一筆。

**登入失敗的日誌**。每次登入失敗寫一筆 `LOGIN_FAILED`，含 realm、IP、錯誤代碼與 `account_known`，不含使用者輸入的帳號。

* 帳號存在時，以審計是否新增判斷，不會重複。
* 帳號不存在時沒有審計可比對，只寫發生時間晚於 `pulled_until` 的事件，避免重疊的 5 分鐘重複計數。極少數在拉取瞬間才寫入 Keycloak 的事件會漏記；程式在一輪中途當機時會重複。

### 指標

| 指標 | 來源 |
| ----- | ----- |
| `mercato_iam_login_failed_total`、`mercato_iam_account_locked_total` | 事件拉取，延遲約 30 秒，不帶 IP 標籤 |
| `mercato_iam_account_status_changed_total`、`mercato_iam_role_changed_total` | 管理服務 |
| `mercato_iam_jwks_unavailable_total` | 從現有的 `mercato_iam_auth_failures_total` 拆出 |
| `mercato_iam_authz_lookup_seconds` | 每次請求的授權查詢 |
| `mercato_iam_keycloak_sync_oldest_pending_seconds`、`mercato_iam_keycloak_sync_failed_total` | 同步 worker |
| `mercato_iam_event_pull_lag_seconds`、`mercato_iam_event_pull_gap_total` | 事件拉取。後者在寫入缺口紀錄時加 1，每日比對則加上補到的筆數 |
| `mercato_iam_event_settings_mismatch_total` | 事件拉取。每次拉取前發現 Keycloak 的事件設定與預期不符就加 1 |

「單一 IP 5 分鐘失敗 20 次」改用 Loki 查登入失敗的結構化日誌。IP 不可當 Prometheus 標籤，否則時間序列會無限增加。入口層的 `429` 次數另外監控，作為調整門檻的依據。

## 七、權限與 API

### 7.1 角色與權限矩陣

| 權限點 | `SUPER_ADMIN` | `OPS_ADMIN` | `BUYER` |
| ----- | :-----: | :-----: | :-----: |
| `iam:account:read` | ✓ | | |
| `iam:account:create` **保留** | ✓ | | |
| `iam:account:disable`（員工停用與啟用） **保留** | ✓ | | |
| `iam:account:suspend`（買家停權與解封） **保留** | ✓ | | |
| `iam:account:unlock` **保留** | ✓ | | |
| `iam:role:read` | ✓ | | |
| `iam:role:manage`（角色、權限、指派） **保留** | ✓ | | |
| `audit:log:read` | ✓ | | |
| `outbox:event:read` | ✓ | ✓ | |
| `outbox:event:replay` | ✓ | | |
| `catalog:product:read`、`catalog:product:write`、`catalog:product:publish` | ✓ | ✓ | |
| `catalog:category:write` | ✓ | ✓ | |
| `inventory:stock:read`（庫存與流水查詢） | ✓ | ✓ | |
| `inventory:stock:adjust` | ✓ | ✓ | |
| `order:read`、`order:ship`、`order:cancel` | ✓ | ✓ | |
| `iam:self:read`、`iam:self:revoke_sessions` | ✓ | ✓ | ✓ |
| `cart:own:manage`、`checkout:own:create`、`order:own:read`、`order:own:cancel`、`order:own:confirm_receipt` | | | ✓ |
| `payment:own:create` | | | ✓ |
| `payment:own:read` | | | ✓ |
| `payment:refund:read` | ✓ | ✓ | |
| `payment:refund:retry` | ✓ | ✓ | |
| `payment:reconciliation:read` | ✓ | ✓ | |
| `payment:reconciliation:run` | ✓ | ✓ | |
| `payment:reconciliation:resolve` | ✓ | ✓ | |
| `payment:refund:manual_settle` **保留** | ✓ | | |

* `inventory:stock:read` 與調帳權限分開。IAM V4 將讀取權限指派給 `SUPER_ADMIN` 和 `OPS_ADMIN`，詳見[庫存設計 §六](inventory.md#六權限)。
* **保留權限只能屬於 `SUPER_ADMIN`**。`iam:role:manage` 能指派 `SUPER_ADMIN`，放進自訂角色就等於讓持有人自行升級；四項帳號權限能開帳、停用、停權或解鎖，`payment:refund:manual_settle` 能人工結案退款。以 `permissions.is_reserved` 標示，API 與[資料庫約束](#42-鍵與約束)各擋一次。
* `SUPER_ADMIN` 的權限也是資料列，程式不寫「超級管理員一律放行」。
* 新增權限點由使用它的 PR 加一份 `iam` migration，並同時決定指派給哪些角色、是否保留；只有程式碼認得的權限點才有意義，所以不提供新增權限點的 API。
* 商品、庫存、訂單的後台權限在 P0a 第 11 項啟用時以實際 API 為準。
* P2 預留角色 `SELLER_OWNER`、`SELLER_STAFF`（`BUYER` realm、`SELLER` 範圍）與 `CUSTOMER_SUPPORT`、`FINANCE_AUDITOR`、`WAREHOUSE_STAFF`（`STAFF` realm）P0 不建立資料。
* 管理 API 只能建立 `STAFF`、`PLATFORM` 的角色，因此後台權限不會被設定給買家角色。P2 開放賣家角色時要重新設計這道檢查。

### 7.2 API 邊界

所有方法都需登入。`reason` 去除前後空白後須為 5 至 500 字（以 Unicode 字元計），不符就回 `400 INVALID_REQUEST`，不可截斷後接受。清單分頁規則同 `mercato.md` 第 5 項，回應為 `items`、`nextCursor`、`hasMore`。請求與回應的完整定義見 [OpenAPI](../api/iam-openapi.yaml)。

**由 Keycloak 頁面提供，mercato 沒有對應 API**：註冊、Email 驗證與重寄、登入、忘記密碼、改密碼、綁定 MFA、登出目前裝置。

| 方法與路徑 | 權限點 | 重要欄位 | 成功 | 特有錯誤 |
| ----- | ----- | ----- | :-----: | ----- |
| `GET /api/v1/me`（既有） | `iam:self:read` | `accountId`（取代現有的 `subjectId`）、`displayName`（可為空）、`realm`、`roles`、`permissions` | 200 | |
| `POST /api/v1/me/sessions/revoke-all` | `iam:self:revoke_sessions` | | 202 | |
| `GET /api/v1/admin/me` | `iam:self:read` | 同 `/me`，供 P1 後台決定顯示哪些功能 | 200 | |
| `POST /api/v1/admin/me/sessions/revoke-all` | `iam:self:revoke_sessions` | | 202 | |
| `GET /api/v1/admin/iam/accounts` | `iam:account:read` | `realmType`（必填）；篩選 `status`、`email` | 200 | |
| `GET /api/v1/admin/iam/accounts/{accountId}` | `iam:account:read` | 狀態、角色指派、`version`、`keycloakSync` | 200 | |
| `POST /api/v1/admin/iam/staff-accounts` | `iam:account:create`＋`iam:role:manage` | `email`、`displayName`、`roles[]`、`reason` | 201 | `ACCOUNT_ALREADY_EXISTS` |
| `POST /api/v1/admin/iam/accounts/{accountId}/setup-email` | `iam:account:create` | `reason`；只限員工 | 202 | `INVALID_STATUS_TRANSITION` |
| `POST /api/v1/admin/iam/accounts/{accountId}/disable`、`/enable` | `iam:account:disable` | `reason`；只限員工 | 200 | `LAST_SUPER_ADMIN`（只有停用）、`INVALID_STATUS_TRANSITION` |
| `POST /api/v1/admin/iam/accounts/{accountId}/suspend`、`/unsuspend` | `iam:account:suspend` | `reason`；只限買家 | 200 | `INVALID_STATUS_TRANSITION` |
| `POST /api/v1/admin/iam/accounts/{accountId}/unlock` | `iam:account:unlock` | `reason`；解除暴力破解鎖定 | 202 | `INVALID_STATUS_TRANSITION` |
| `POST /api/v1/admin/iam/accounts/{accountId}/roles` | `iam:role:manage` | `roleId`、`scopeType`、`scopeId`、`reason`；只限員工 | 201 | `SELF_ROLE_CHANGE_FORBIDDEN`、`INVALID_STATUS_TRANSITION` |
| `POST /api/v1/admin/iam/accounts/{accountId}/roles/{assignmentId}/revoke` | `iam:role:manage` | `reason` | 200 | `SELF_ROLE_CHANGE_FORBIDDEN`、`LAST_SUPER_ADMIN`、`INVALID_STATUS_TRANSITION` |
| `GET /api/v1/admin/iam/roles`、`/permissions` | `iam:role:read` | 角色含權限點與 `version`；權限點含 `reserved` | 200 | |
| `POST /api/v1/admin/iam/roles` | `iam:role:manage` | `roleCode`、`displayName`、`permissionCodes[]`、`reason` | 201 | `ROLE_CODE_EXISTS`、`RESERVED_PERMISSION` |
| `PUT /api/v1/admin/iam/roles/{roleId}/permissions` | `iam:role:manage` | 完整的 `permissionCodes[]`、`expectedVersion`、`reason` | 200 | `SELF_ROLE_CHANGE_FORBIDDEN`、`SYSTEM_ROLE_IMMUTABLE`、`RESERVED_PERMISSION`、`VERSION_CONFLICT` |
| `GET /api/v1/admin/audit-logs`（既有） | `audit:log:read` | 補游標分頁與 `from`、`to` 時間篩選，見[第六節](#六審計) | 200 | |
| `GET /api/v1/admin/outbox/events`（既有） | `outbox:event:read` | 行為不變 | 200 | |
| `POST /api/v1/admin/outbox/{eventId}/replay`（既有） | `outbox:event:replay` | 行為不變 | 200 | `EVENT_NOT_FAILED` |
| `POST /api/v1/me/deactivation`（P1） | P1 決定 | 二次確認方式 P1 決定 | P1 | `UNFINISHED_ORDERS` |

停用 `SUPER_ADMIN` 或移除其角色時，成功回應另含 `warnings`，見 [5.7](#57-p0-的畫面範圍)。

移除角色用 `POST .../revoke` 而不是 `DELETE`，因為必須帶 `reason`，而 `DELETE` 的請求內容不保證會被送達。

成功回應：開帳與狀態異動回完整帳號詳情，指派角色回該筆指派，移除角色回 `assignmentId` 與 `accountId`；`202` 沒有內容。

輸入與適用對象：

* **請求內容有錯回 `400`，網址上的帳號不適用這個操作回 `409 INVALID_STATUS_TRANSITION`**。前者例如指派不存在或屬於買家的角色；後者例如對買家重寄設定信或指派角色、對非 `ACTIVE` 帳號重寄設定信或解鎖。
* 停用、啟用、停權、解封先檢查帳號類型，再判斷是否為重複操作。`enable` 用在買家、`unsuspend` 用在員工，一律回 `409`。
* 買家的 `BUYER` 角色不能移除，回 `409 INVALID_STATUS_TRANSITION`。
* 已停用的員工仍可指派或移除角色，重新啟用後生效。
* 開帳的 `displayName` 選填，`roles[]` 至少一筆，含重複的角色回 `400`。
* `permissionCodes[]` 含不存在或重複的權限點回 `400`。建立角色至少要有一個權限點；修改時可以清空。
* `roleCode` 格式為 `^[A-Z][A-Z0-9_]{2,63}$`。`ADMIN`、`OPERATOR`、`SYSTEM`、`NONE`、`KEYCLOAK_ADMIN` 不可使用，回 `400`，避免與舊角色或審計的特殊值混淆。
* 帳號清單的 `realmType` 必填，沒帶回 `400`。`email` 篩選是不分大小寫的完整比對。存取日誌與追蹤資料必須遮罩這個參數。

登出所有裝置的撤銷是背景執行，前端收到 `202` 後要自己呼叫 Keycloak 登出，結束目前裝置的 Session。

現有的 `GET /api/v1/buyers/{buyerId}/profile` 只是測試用路徑，實作時移除。刪除前要先把整合測試中「不能看別人資料」的檢查移到別的端點。

冪等與併發：

* 移除自己的 `SUPER_ADMIN`，即使自己是最後一位，也回 `403 SELF_ROLE_CHANGE_FORBIDDEN`。
* 停用、啟用、停權、解封：重送視為重複，見[第三節](#三帳號狀態)。併發時以帳號列鎖排隊，後到的依最新狀態判斷。
* 指派角色：同一角色與範圍已存在時回 `200` 與既有指派，不重複寫審計。移除已不存在的指派回 `404`。
* 開帳：以 Email 為自然鍵。回應遺失後重送會得到 `409`，管理員改用 Email 查詢確認。
* 修改角色權限：整組取代，以 `expectedVersion` 防止覆蓋別人的修改。同時違反多項時，檢查順序為 `400` → `404` → `SELF_ROLE_CHANGE_FORBIDDEN` → `SYSTEM_ROLE_IMMUTABLE` → `RESERVED_PERMISSION` → `VERSION_CONFLICT`。
* 修改角色權限時，送出與現況相同的權限仍算一次異動，`version` 加 1 並寫審計。
* 建立角色：同時違反多項時，檢查順序為 `400` → `RESERVED_PERMISSION` → `ROLE_CODE_EXISTS`。
* 帳號與角色的 `version` 從 1 開始。
* 建立或修改員工角色時，若含買家專屬權限（`*:own:*`），整筆回 `400 INVALID_REQUEST`，不寫入角色或審計紀錄。
* 建立角色與修改角色權限：`permissionCodes[]` 含任何保留權限就整筆拒絕，不會略過後繼續，並以獨立交易寫入 `DENIED` 審計。
* `202` 代表已記錄並會執行，不代表 Keycloak 已完成；用帳號詳情的 `keycloakSync`（`PENDING`、`DELAYED`、`SYNCED`）查看。帳號沒有待同步工作時回 `SYNCED`；從 `pending_since` 起等待超過 2 分鐘回 `DELAYED`，代表仍在自動重試，不是失敗。

### 7.3 錯誤碼

通用錯誤（`400`、`401`、`403 FORBIDDEN`、`404`、`500`、`503`）照 [`mercato.md`](../mercato.md) 第六節。`400` 以選填的 `details.errors[]` 指出欄位，每筆含 `field`、固定代碼 `code`（`REQUIRED`、`TOO_SHORT`、`TOO_LONG`、`INVALID_FORMAT`、`INVALID_VALUE`）與 `reason`。IAM 新增：

| 狀態 | `code` | 情況 |
| ----- | ----- | ----- |
| 403 | `ACCOUNT_NOT_ACTIVE` | 帳號不是 `ACTIVE`；不透露是哪一種狀態 |
| 403 | `SELF_ROLE_CHANGE_FORBIDDEN` | 改自己的角色，或改自己持有角色的權限；優先於 `LAST_SUPER_ADMIN` |
| 409 | `LAST_SUPER_ADMIN` | 會使 `ACTIVE` 的 `SUPER_ADMIN` 變成 0 位，含停用自己與併發時較晚取得鎖的一方 |
| 409 | `INVALID_STATUS_TRANSITION` | 不在狀態圖上的轉換，或網址上的帳號不適用這個操作。含對買家用 `disable`、`enable`、`setup-email` 或指派角色，對員工用 `suspend`、`unsuspend`，對非 `ACTIVE` 帳號用 `setup-email`、`unlock`，以及移除買家的 `BUYER` 角色 |
| 409 | `ACCOUNT_ALREADY_EXISTS` | 開帳的 Email 已存在 |
| 409 | `ROLE_CODE_EXISTS` | 角色代碼重複 |
| 409 | `SYSTEM_ROLE_IMMUTABLE` | 修改系統角色的權限；操作者自己持有該角色時先回 `SELF_ROLE_CHANGE_FORBIDDEN` |
| 409 | `VERSION_CONFLICT` | `expectedVersion` 不是最新 |
| 409 | `RESERVED_PERMISSION` | 建立角色或修改角色權限時，內容含保留權限 |
| 409 | `UNFINISHED_ORDERS` | P1：有未完成訂單，不能註銷 |

`mercato.md` 目前沒有上表任何一個代碼，全部都要補進去，見 [D17](#十需求差異與決定)。

### 7.4 `iam.api` 契約

其他模組只能使用 `iam.api`，也不可讀 Token 或 `mercato_iam`。

| 介面 | 內容 | 使用者 |
| ----- | ----- | ----- |
| `ActorContext`（既有） | `currentActor()`、`requireBuyer()`、`requireStaff()`、`assertBuyerOwnership(ownerId)` 維持；新增 `requirePermission(code)` 與 `requirePermission(code, sellerId)` | 全部模組 |
| `AuthenticatedActor`（既有） | 新增 `accountId()`（等於 `subjectId()`）與 `permissions()`；`roles()`、`isAdmin()`、`isOperator()` 過渡後移除 | 全部模組 |
| `AuditLogWriter`（既有） | 新增 `recordFailed(...)`，獨立交易；`AuditLogEntry` 增加選填的 IP 與 User-Agent，沒填時由目前的 HTTP 請求取得；另增加來源（預設 `MERCATO`）、去重鍵與發生時間，後兩者只有 `KEYCLOAK` 事件要填，而且必填 | 後台寫入 |
| `AccountDeactivationCheck`（P1） | `iam` 定義、`ordering` 實作：輸入 `accountId`，回傳是否有未完成訂單與訂單編號 | `ordering` |

* 權限檢查用 `@PreAuthorize("hasAuthority('order:ship')")` 或 `requirePermission`，不可用 `hasRole`。
* `hasAuthority` 只看得到 `PLATFORM` 範圍的權限。`SELLER` 範圍的權限只能用 `requirePermission(code, sellerId)`，忘記帶範圍時會被拒絕，不會誤放行。
* **相依方向**：`ordering → iam`，`iam` 不可呼叫 `ordering`，否則形成循環並被 `arch-tests` 擋下。`iam` 在註銷時呼叫所有 `AccountDeactivationCheck` 實作；任一失敗或沒有任何實作，都拒絕註銷。
* 背景工作沒有 `ActorContext`，不做使用者授權；寫審計時操作者填 `SYSTEM`。
* 買家自動建檔（`BUYER_ACCOUNT_CREATE`）與員工匯入（`STAFF_ACCOUNT_IMPORT`）的審計，操作者也都是 `SYSTEM`。
* 使用者停權後，`ordering` 不需處理：新請求在進入模組前就被擋下，進行中的訂單照常履約。

## 八、從 `ADMIN`／`OPERATOR` 過渡到權限點

每一步都能獨立部署，也能退回前一步。用設定 `mercato.security.authorization-source` 切換授權來源。

| 步驟 | 內容 | 行為變化 | 退回方式 |
| ----- | ----- | ----- | ----- |
| 1 | 部署新表與種子 | 無 | 新表沒有人用，不需處理 |
| 2 | 程式改檢查權限點。設定為 `token`：Token 的 `ADMIN`、`OPERATOR`、`BUYER` 對應到 `SUPER_ADMIN`、`OPS_ADMIN`、`BUYER` 的權限 | 無；`OPS_ADMIN` 暫時保留 `audit:log:read` | 退回前一版程式 |
| 3 | 以一次性指令把 staff realm 既有員工匯入 `accounts` 與 `account_roles`，可重複執行。收回 `token` 對應中 `OPS_ADMIN` 的 `audit:log:read`（D15），再把設定改為 `shadow`：仍以 Token 判斷，同時查資料庫並比對，不一致就寫日誌與指標；買家開始自動建檔 | 多了查詢與建檔；`OPS_ADMIN` 不能再查審計 | 設定改回 `token` |
| 4 | 符合下列全部條件後，設定改為 `database` | 停權與撤權即時生效；沒有資料列的員工被拒 | 設定改回 `shadow` |
| 5 | 開放 IAM 管理 API 與同步 worker | 可以停權、開帳、改角色 | 關閉管理 API；步驟 4 不受影響 |
| 6 | 移除 `token`、`shadow`、`MercatoRole`、realm 內的角色與 `users_profile` | 無 | 之後不可退回 `token` |

* 步驟 4 的條件：
  1. 不一致連續 7 天為 0，且每位員工都有資料列。
  2. 切換前重跑員工匯入，結果必須是 `different=0`。修正差異的方法見 [`IAM.md`](../../mercato-infra/local/IAM.md)。
  3. 量過授權查詢，p95 在 5 毫秒內。
  4. 資料庫停機、查詢被鎖住、連著但沒有回應時，請求都會逾時並回 `503`，恢復後回 `200`。三種情形已有整合測試，切換前在目標環境再驗一次。
* 開放步驟 5 之後不可再退到 `shadow` 或 `token`，否則已停權的帳號會恢復權限。要回退必須先關閉管理 API，並確認 Keycloak 同步已全部完成。
* 開發中的模組（例如購物車）合併時若仍用 `hasRole('BUYER')`，在步驟 2 一併改掉。

## 九、需求追溯

| 需求 | 設計位置 |
| ----- | ----- |
| `IAM-FR-001` 訪客邊界 | [2.1](#21-責任分工)、[5.1](#51-每次請求授權)；公開路徑沿用現況 |
| `IAM-FR-002` 註冊與驗證 | [5.1](#51-每次請求授權)、[5.7](#57-p0-的畫面範圍)、[D4、D16、D21](#十需求差異與決定) |
| `IAM-FR-003` 登入、鎖定、MFA | [5.4](#54-員工開帳)、[D1 至 D3](#十需求差異與決定) |
| `IAM-FR-004` 改密碼與登出 | [5.6](#56-登出與改密碼)、[5.7](#57-p0-的畫面範圍)、[D6、D7](#十需求差異與決定) |
| `IAM-FR-005` 員工開帳與 Bootstrap | [5.4](#54-員工開帳)、[5.5](#55-bootstrap) |
| `IAM-FR-006` 角色管理防呆 | [5.3](#53-兩位-super_admin-互相停用)、[7.1](#71-角色與權限矩陣)、[7.2](#72-api-邊界)、[7.3](#73-錯誤碼) |
| `IAM-FR-007` 即時撤權 | [5.1](#51-每次請求授權)、[5.2](#52-停權與-keycloak-同步) |
| `IAM-FR-008` 註銷（P1） | [三](#三帳號狀態)、[7.4](#74-iamapi-契約) |
| `IAM-FR-009` 審計 | [六](#六審計)、[ADR-0010](../adr/ADR-0010-login-event-auditing.md) |
| `IAM-NFR-001` 安全與最小權限 | [2.3](#23-keycloak-服務帳號)、[4.2](#42-鍵與約束)、[5.1](#51-每次請求授權)、[7.1](#71-角色與權限矩陣) |
| `IAM-NFR-002` 審計不可竄改 | [4.4](#44-由-v2-演進)、[六](#六審計) |
| `IAM-NFR-003` 可擴充 | [4.2](#42-鍵與約束)、[7.1](#71-角色與權限矩陣) |
| `IAM-NFR-004` 錯誤處理 | [5.1](#51-每次請求授權)、[7.3](#73-錯誤碼)、[D10](#十需求差異與決定) |
| `IAM-NFR-005` 可觀測性 | [指標](#指標)、[5.2](#52-停權與-keycloak-同步) |

## 十、需求差異與決定

以下全部已決定。與 PRD 不同的條文由 James 另開 PR 更新 `prd-srs.md` 與 `mercato.md`；更新前，差異之處以本節為準。

| # | 需求或現況 | 實際情況 | 決定 | 負責 |
| ----- | ----- | ----- | ----- | ----- |
| D1 | 同一 IP 錯 5 次鎖定並回 `429` | Keycloak [Brute Force](https://www.keycloak.org/docs/26.8.4/server_admin/#password-guess-brute-force-attacks) 只以帳號為單位。本機沒有入口層 | 入口層限流，起始門檻為單一 IP 5 分鐘 20 次，超過回 `429`，上線後依數據調整。不用 5 次，否則同一辦公室或電信 NAT 的使用者會互相影響。入口層看不出登入成敗（失敗也回 `200`），所以計算的是登入（含驗證碼）、註冊與忘記密碼的**請求次數**，合併計算，不是失敗次數。只計算送出表單的請求；開啟頁面、靜態檔與換發 Token 不計入。重寄驗證信是連結而不是表單，也不計入，由每帳號 60 秒冷卻限制 | Dennis |
| D2 | 錯 5 次鎖 15 分鐘，到期計數歸零 | Keycloak 沒有「到期就歸零」的設定，要靠 `maxDeltaTimeSeconds`：距離上次失敗超過它，計數就清除。它也會限制鎖定的實際長度，實測鎖 12 秒、此值 4 秒時，4 秒就解鎖。預設另有「1 秒內連錯兩次鎖 1 分鐘」 | `failureFactor=5`、`waitIncrementSeconds=901`、`maxFailureWaitSeconds=901`、`maxDeltaTimeSeconds=900`、`quickLoginCheckMilliSeconds=0`。以縮短的秒數實測：鎖滿設定時間，到期後計數為 0，再錯一次只算 1 次。**三個值不可都設 900**：秒數捨去會提早不到 1 秒解鎖，實測這時再錯一次就重新鎖滿。官方建議重設時間大於鎖定時間，那會變成到期後再錯一次就鎖。`maxSecondaryAuthFailures` 維持 0，它會永久停用 Keycloak 帳號，與資料庫狀態不一致 | Dennis |
| D3 | 畫面提示帳號已鎖定 | Keycloak 刻意顯示與密碼錯誤相同的訊息，避免洩漏帳號存在 | 保留預設，改在登入頁固定顯示提示，見 [5.7](#57-p0-的畫面範圍) | Alex |
| D4 | 重寄驗證信每 60 秒 1 次、每小時 5 次，超過回 `429` | Keycloak 的[驗證信](https://github.com/keycloak/keycloak/blob/26.8.4/services/src/main/java/org/keycloak/authentication/requiredactions/VerifyEmail.java)與[重設密碼信](https://github.com/keycloak/keycloak/blob/26.8.4/services/src/main/java/org/keycloak/authentication/authenticators/resetcred/ResetCredentialEmail.java)各有獨立的冷卻時間，預設 30 秒，沒有每小時上限，冷卻中也不回 `429`。實測見[下方](#寄信冷卻實測) | 兩處的 `emailResendCooldownSeconds` 都設為 60，註冊與忘記密碼再受 D1 的 IP 限流。放棄「每小時 5 次」，否則要自製 Keycloak 擴充。<br>連結時效：Keycloak 預設兩種信都是 5 分鐘。實測以 realm 屬性 `actionTokenGeneratedByUserLifespan.verify-email=86400` 只把驗證信改為 24 小時，重設密碼信不受影響 | Dennis |
| D5 | 活動圖在登入當下查 `mercato_iam` | Keycloak 不會查我們的資料庫 | 靠同步停用擋登入，靠每次請求檢查擋 API。同步完成前可能登入成功，但所有受保護 API 都回 `403` | |
| D6 | 登出所有裝置或改密碼後，裝置立即失效 | Session 與 Refresh Token 立即失效；已簽發的 Access Token 在到期前仍可使用 | P0 接受最長 5 分鐘：Access Token 效期設為 270 秒，加上 30 秒容許誤差（實測 26.8.4 簽發的效期為 270 秒）。停權與停用不受影響，仍由 5.1 即時阻擋 | Dennis |
| D7 | 改密碼後強制登出**所有**裝置 | [Keycloak](https://github.com/keycloak/keycloak/blob/26.8.4/services/src/main/java/org/keycloak/authentication/requiredactions/UpdatePassword.java) 只在表單帶 `logout-sessions=on` 時登出，而且保留目前這個 Session（實測 3 個 Session 剩 1 個；不帶則 3 個都在）。預設畫面是未勾選的選項 | 保留目前裝置，只登出其他裝置；theme 固定送出該欄位。使用者竄改表單只會影響自己的帳號。<br>未採用：拉到事件後約 30 秒內登出全部裝置，因為使用者剛改完密碼就會被登出。<br>忘記密碼採同一條規則，理由與實測見 [5.6](#56-登出與改密碼) | Alex |
| D8 | 首次登入「更新臨時密碼」 | 本設計不產生臨時密碼，由本人從信件設定 | 採本設計，管理員不經手密碼 | |
| D9 | `IAM-FR-007` 提到 `DELETED` 狀態 | 與 `DEACTIVATED` 重複 | 不採用。註銷終態只有 `DEACTIVATED`，以 `anonymized_at` 記錄去識別化時間。原 Email 能否重新註冊留給 P1 決定：要禁止重用，就必須留下可比對的資料（例如 Email 雜湊），和不可逆去識別化衝突；允許重用則以新的 `sub` 建立新帳號，與舊資料無關 | P1 決定 |
| D10 | 不透露 Email 是否已註冊 | Keycloak 註冊頁在 Email 重複時會顯示已存在；登入與忘記密碼沒有這個問題 | P0 接受，由入口層限流降低大量探測 | Dennis |
| D11 | 交棒清單要求 `/api/v1/auth/**` 的 OpenAPI | 登入相關都是 Keycloak 頁面 | 不建立這組路徑 | |
| D12 | 登入失敗都要寫審計 | 不存在的帳號任何人都能大量嘗試，會灌爆只能新增的審計表 | 帳號存在的才寫審計；不存在的只寫日誌與指標，與 `401` 的處理一致 | Joe |
| D13 | 審計記錄 IP | IP 與 User-Agent 屬個資，PRD 沒有保存期限 | 分表保存 180 天後清除，見[第六節](#六審計) | Hank |
| D14 | 最後一位 `SUPER_ADMIN` 以 `ACTIVE` 計算 | 剛開帳、還沒設定密碼的人也算 `ACTIVE`。停用唯一能登入的人後，暫時沒有人能管理系統 | P0 維持以 `ACTIVE` 計算，不加欄位；停用時的提示見 [5.7](#57-p0-的畫面範圍)。發生時由維運在 Keycloak Admin Console 對仍是 `ACTIVE` 的 `SUPER_ADMIN` 重寄設定信（`UPDATE_PASSWORD`、`CONFIGURE_TOTP`），由本人完成後登入。不可直接在 Keycloak 啟用被停用的人，資料庫仍會拒絕 | Dennis |
| D15 | 目前 `OPERATOR` 可查審計；PRD 的 Use Case 圖只有 `SUPER_ADMIN` | 過渡會讓現有營運人員失去這項功能 | 依 PRD 收回，在過渡步驟 3 執行 | Joe |
| D16 | 完成 Email 驗證後建立買家主檔 | Keycloak 驗證完成不會通知我們 | 首次呼叫受保護 API 時建檔。註冊後從未使用的人不會出現在後台清單 | |
| D17 | `mercato.md` 與 PRD 不一致：角色仍是 `ADMIN`／`OPERATOR`、停用「最慢於到期時生效」、沒有 IAM 錯誤碼、P0 ADR 清單沒有 0008 至 0010 | 本 PR 不改 `mercato.md` 與 `prd-srs.md` | 由獨立的文件 PR 更新，在 Joe 與 Hank 開工前完成，並標明哪些行為尚未上線。`application.yml` 的對應註解在過渡步驟 4 上線時再改 | James |
| D18 | Keycloak 固定在 26.1 | 26.1 已停止支援，事件也沒有 ID。目前[只有 26.8 仍受支援](https://endoflife.date/keycloak) | 先升級，再實作同步與事件拉取。目標 **26.8.4**（2026-12-21 發布），映像固定到修補版號。兩份 realm JSON 可直接匯入；與 26.1 的差異見[下表](#升級到-2684-的影響) | Dennis |
| D19 | 兩個前端 client 開啟 `directAccessGrantsEnabled` | 可以繞過託管頁面，直接用密碼換 Token | 部署環境關閉；本機若測試需要，另建測試專用 client | Dennis |
| D20 | 員工遺失手機時的 MFA 重設 | PRD 只要求審計，沒有定義由誰操作 | P0 由維運在 Keycloak Admin Console 移除憑證，經管理事件進入審計；不提供 API | Dennis |
| D21 | 註冊時提交 Email 與密碼；未驗證就登入時，要提示並提供重寄入口 | [26.7 起](https://www.keycloak.org/docs/26.8.4/upgrading/#verify-email-required-before-credentials-setup-during-user-self-registration)預設改為驗證 Email 之後才設定密碼。實測未驗證的人沒有密碼，登入只會看到「帳號或密碼錯誤」，要改走忘記密碼 | 採新流程，使用 26.8.4 預設，**不開啟**「Always set password on register form」。理由：<br>1. 避免別人先用受害者的 Email 設好密碼，等本人點了驗證信後登入。<br>2. 避免重新登入繞過寄信冷卻：實測開啟該選項時，60 秒內註冊後再登入 3 次共寄出 4 封。<br>登入頁固定提示從忘記密碼重新收信，流程見 [5.7](#57-p0-的畫面範圍) | Alex、Dennis |

### 寄信冷卻實測

以 26.8.4、新註冊流程、兩種信的冷卻都設 60 秒測試，帳號尚未驗證：

| 動作 | 該次新增的信 |
| ----- | ----- |
| 註冊 | 驗證信 1 封 |
| 60 秒內連續送出 5 次忘記密碼 | 重設密碼信 1 封，其餘被擋下，畫面仍顯示已寄出 |
| 另一個帳號同時送出 8 次忘記密碼 | 重設密碼信 1 封 |
| 滿 62 秒後再送出忘記密碼 | 重設密碼信 1 封 |
| 開啟重設密碼信的連結 | 驗證信 1 封；換瀏覽器重開連結會**再寄 1 封，不受冷卻限制** |
| 在該頁按重寄驗證信 | 0 封，顯示剩餘秒數 |

* 不知道信箱內容的人，每 60 秒最多讓一個 Email 收到 2 封：驗證信與重設密碼信各 1 封，因為兩個冷卻互相獨立。
* 不受冷卻限制的情況必須先拿到重設密碼信，只有信箱持有人做得到，可以接受。

### 升級到 26.8.4 的影響

以 26.8.4 重跑先前在 26.1.5 的實測。停用後 Session 仍在、重新啟用後舊 Refresh Token 可用、登出後失效、停用中不能寄設定信、對已啟用帳號送 `enabled=true` 會清除鎖定、Email 不分大小寫重複會被拒，結果都相同。不同之處：

| 項目 | 26.1.5 | 26.8.4 | 影響 |
| ----- | ----- | ----- | ----- |
| Admin API 授權 | 有角色即可 | 另需 `kc-admin-api` scope，且網址要一致 | [2.3](#23-keycloak-服務帳號)；沒設定時同步與拉取全部 `401` |
| 事件 | 無 ID、只能以日期篩選、固定由新到舊 | 有 ID、可用毫秒篩選、可由舊到新 | [ADR-0010](../adr/ADR-0010-login-event-auditing.md) 的拉取方式簡化 |
| 註冊 | 表單直接設定密碼 | 預設驗證 Email 後才設定 | D21 |
| 重寄驗證信 | 無限制 | 有冷卻時間 | D4 |
| 失敗計數 | 依原始碼，紀錄不會自動消失 | 紀錄只保留 `maxDeltaTimeSeconds` | D2 的參數 |
| 改密碼畫面 | 「登出其他裝置」預設勾選 | 預設不勾選 | D7，theme 必須處理 |
| 設定信連結 | 未實測 | 只有用過的那一封失效，其他封到期前仍有效 | [5.4](#54-員工開帳) |

## 十一、下一步

**Joe**

1. 先做 5.1 的授權檢查與過渡步驟 2、3，重點是一次請求只查一次，以及 `403`、`503` 的例外對應。
2. 同步 worker 使用獨立執行緒與短交易；測試要包含租約過期、解封與停權交錯、Keycloak 停機超過 10 分鐘後恢復。
3. 後台寫入共用一個取鎖入口，統一 5.3 的鎖順序。
4. 停用 `SUPER_ADMIN` 或移除其角色時回傳 5.7 的 `warnings`。

**Hank**

1. 依第四節寫 V3 起的 migration，把 4.2 的每一條拒絕情況寫成整合測試，並確認保留權限剛好是 7.1 標示的六項。
2. 依 7.2、7.3 寫 OpenAPI，含 5.7 的 `warnings`；不包含 `/api/v1/auth/**`。
3. `audit_logs` 只新增欄位與放寬 CHECK，不可用 `UPDATE` 回填。

**Alex**

1. 完成 5.7 列出的三處 theme 修改。自製 SPA 的畫面排到 P1。

**Mary**

1. RTM 以第九節為起點，驗收依第十節的決定撰寫；PRD 對應條文由 James 更新。
2. 併發測試：互相停用、三位管理員的連鎖停用、同一買家 50 個併發首次請求、同時執行兩個 Bootstrap。
3. 停權測試分兩段驗證：commit 後 API 立即 `403`；Keycloak 登出則等 `keycloakSync` 為 `SYNCED` 再驗。
4. 權限提升測試：建立角色與修改權限時放入任一保留權限，都回 `409 RESERVED_PERMISSION` 且留下 `DENIED` 審計。
5. 註冊與改密碼測試：5.7 的每一條註冊路徑、忘記密碼的寄信冷卻、改密碼後目前裝置保留而其他裝置失效、三處 theme 提示與欄位；忘記密碼逐列驗證 5.6 的實測表，其他裝置一律失效，執行重設的瀏覽器依表中結果。
6. 故障測試：授權查詢時資料庫中斷或沒有回應回 `503`、Keycloak 停機時停權仍成功。

**Dennis**

1. 先把 compose 升級到 26.8.4（D18），再做 realm 設定：
   * D2 的鎖定參數、staff 的 OTP 設為 `REQUIRED`、事件保存 7 天，保存類型要含 `REGISTER`。
   * D4：驗證信（`VERIFY_EMAIL` 必要動作）與重設密碼信（Reset Credentials flow 的 Send Reset Email）的 `emailResendCooldownSeconds` 都設為 60。
   * D4：realm 屬性 `actionTokenGeneratedByUserLifespan.verify-email` 設為 86400；共用的 `actionTokenGeneratedByUserLifespan` 維持 300，不可調高，否則重設密碼信也會變長。
   * D6：兩個 realm 的 `accessTokenLifespan` 都設為 270。
   * D21：買家 realm 開啟 `verifyEmail` 與 `resetPasswordAllowed`，不開啟「Always set password on register form」。要讓註冊只填 Email，另開啟 `registrationEmailAsUsername`，並在 User Profile 把 `firstName`、`lastName` 設為選填且使用者不可見（實測可用）。
   * SMTP，本機可用假信箱容器。
2. 建立 2.3 的服務帳號（含 `kc-admin-api` scope 與固定的 `hostname`）與 Secret 管理。
3. 建立入口層與 IP 限流（D1）：單一 IP 5 分鐘 20 次，超過回 `429`；依 D1 只計算登入、註冊與忘記密碼的表單送出，並監控觸發次數以便調整。
4. 告警：PRD 列出的五項，加上最舊待同步工作超過 2 分鐘（Warning）與 5 分鐘（Critical）、事件拉取延遲超過 10 分鐘。Bootstrap 指令也由此產出。
5. 復原手冊：所有管理員都無法登入時的處理，包含 D14 的重寄設定信步驟。操作手冊另寫 5.7 的停用前確認與 D20 的 MFA 重設。D20 的事件沒有原因與工單號，要在工單記錄這兩項與操作時間，供對照審計。
