# ADR-0001：統一命名規範、Schema-per-Module 與邊界強制把關

- **狀態**：Accepted
- **日期**：2026-12-28
- **對應版本 / 階段**：`mercato` v1.5 / P0a（批次一 PR #4、#5、#6、#8、#9 已合併；批次二設計定稿）
- **相關文件**：
  - [mercato.md](../mercato.md)（第一、六、九、十二節）
  - [p0a-test-plan.md](../p0a-test-plan.md)（第六節：第一批驗收）
  - [p0a-batch1-acceptance.md](../qa/p0a-batch1-acceptance.md)（P0a 批次一驗收報告）
  - [ADR-0002：模組化單體起步與微服務拆分觸發條件](ADR-0002-modular-monolith-first-and-split-criteria.md)
  - 實作參照：`mercato-core/arch-tests/src/test/java/io/github/joe830507/mercato/arch/ModuleBoundaryRules.java`、`mercato-core/arch-tests/src/test/java/io/github/joe830507/mercato/arch/ModuleArchitectureTest.java`、`mercato-core/app/src/main/java/io/github/joe830507/mercato/ModuleFlywayConfiguration.java`

---

## 背景與問題（Context）

`mercato` 定位為對標綜合型電商複雜度的分散式平台演練與作品集，涵蓋身份認證、商品目錄、搜尋、購物車、庫存、訂單、金流等七個核心領域，並在 P2 規劃多賣家拆單與獨立微服務拆分。

在單體起步的專案中，最常見的架構退化路徑有三個：

1. **命名與邊界缺乏全域慣例**：Package、資料表、Topic、Redis Key 各自為政，導致共用 `common`/`core` 模組迅速膨脹成無所不包的大雜燴，任何領域變更都會牽動整個系統。
2. **資料庫層隱性耦合**：所有模組共用同一個 `public` Schema 並任意建立跨領域外鍵或跨表 `JOIN`，即使程式碼分了 Maven 模組，實際上仍鎖死在同一套資料庫結構裡，未來拆分服務時面臨極高的資料遷移成本。
3. **邊界僅靠口頭規範或 Code Review**：缺乏自動化把關時，只要排程緊張就會出現「暫時直接注入別人的 Repository」或「Flyway migration 檔名拼錯被靜默略過」等技術債，使模組邊界在幾週內形同虛設。

此外，雖然 P0 只以單一自營賣家上線，若一開始未在資料模型中預留多賣家維度，P2 導入多賣家入駐與拆單時將被迫重寫核心交易表與金流綁定關係。

---

## 決策（Decision）

### 1. 統一 `mercato` 全系統命名階層

所有基礎設施、程式碼套件與訊息契約統一以純小寫、品類中立的 `mercato` 作為根前綴：

| 層級 | 命名規則 | 設計意圖 |
| :--- | :--- | :--- |
| Java Package / Maven Group | `io.github.<user>.mercato.<domain>` | 統一根套件，避免建立無邊界的 `common`/`core` 領域雜燴 |
| 領域模組（P0 單體內模組） | `iam`、`catalog`、`search`、`cart`、`inventory`、`ordering`、`payment` | 以純 Bounded Context 命名；P2 拆為獨立服務時才加 `-service` 後綴 |
| 共用技術庫 | `io.github.<user>.mercato.libs.*` | 僅限橫切技術與純契約（`event-envelope`、`outbox-core`、`observability-starter`、`test-support`），禁止承載業務邏輯 |
| PostgreSQL Schema | `mercato_<module>`（7 個領域 Schema）＋ `mercato_outbox`（P0a 基礎設施 Schema） | Schema-per-Module 隔離領域資料所有權；`mercato_outbox` 僅由 `libs/outbox-core` 獨佔管理 |
| Kafka Topic（P2 起） | `mercato.<domain>.events.v1`、`mercato.<domain>.commands.v1`、`mercato.<domain>.events.v1.dlq.<consumer>` | 以 `專案.領域.事件/指令.版本` 隔離演進版本、指令通道與消費者 DLQ |
| Redis Key | `mercato:inv:sku:{skuId}:soldout`、`mercato:ratelimit:{scope}:{id}` | 冒號階層＋固定前綴，明確區分用途且不承載交易真相 |
| 容器與 K8s Namespace | `ghcr.io/<user>/mercato-core:<ver>`、`mercato-local` / `mercato-staging` | 清楚區分映像版本與部署環境 |

### 2. 七個獨立 PostgreSQL Schema 與三層 Flyway 動態探索／檔名驗證

在單一 PostgreSQL 執行個體內，為 7 個基準領域模組各自配置獨立 Schema（已於 `mercato.md` v1.3 補齊並對齊 `mercato_search`）：

- `mercato_iam`
- `mercato_catalog`
- `mercato_search`
- `mercato_cart`
- `mercato_inventory`
- `mercato_ordering`
- `mercato_payment`

此外，在 P0a 模組化單體階段額外配置一個共用基礎設施 Schema **`mercato_outbox`**（存放 `outbox_events` 與 `processed_events`），由 `libs/outbox-core` 獨佔擁有與遷移管理：領域模組**僅能透過 `OutboxWriter` 與 `InboxGuard` 互動，嚴禁直接以 SQL 查詢或寫入 `mercato_outbox`**；未來在 P2 將任一模組拆為獨立微服務時，該服務即隨 `outbox-core` 帶走自己專屬的 Outbox／Inbox Schema 與資料表，維持零業務層改造（詳見 [ADR-0004](ADR-0004-transactional-outbox-and-event-publisher-abstraction.md)）。

嚴格禁止跨 Schema 外鍵（Foreign Key）、跨 Schema `JOIN` 與跨模組共用 JPA Entity。為確保每個模組的資料庫演進獨立並降低人為失誤靜默失敗的風險，在 `ModuleFlywayConfiguration` 建立**三層 Flyway 防護機制**：

1. **第一層（Classpath 動態探索、誤放攔截與正則快速失敗，已於 PR #4 補強合併）**：透過 `PathMatchingResourcePatternResolver` 掃描 `classpath*:db/migration/*/*`（略過隱藏檔與目錄），並同步掃描 `classpath*:db/migration/*` 與 `classpath*:db/migrations/**`；在啟動期與建置期主動拒絕直接誤放於 `db/migration/` 根目錄的檔案或錯拼複數目錄 `db/migrations/` 下的資源（同時相容展開式 Classpath 與 Spring Boot 4 `jar:nested:` fat JAR）。正則表達式強制校驗模組目錄名稱（`^[a-z][a-z0-9_]*$`）與 migration 檔名（`^(?:V\d+(?:[._]\d+)*|R)__.+\.sql$`），完整支援 `V2_1__` 多段底線版本號與僅含 `R__` 的模組；任何不合規的目錄名、錯拼檔名（如 `v1__init.sql` 或單底線 `V2_init.sql`）或零 migration 狀態皆會在啟動當下拋出 `IllegalStateException` 快速失敗。
2. **第二層（Flyway 引擎級獨立 Schema 遷移與命名驗證）**：針對每個被發現的模組獨立組裝 `Flyway` 實例，設定專屬 `.schemas("mercato_" + module)`、`.defaultSchema("mercato_" + module)`、`.createSchemas(true)`、`.locations("classpath:db/migration/" + module)`、專屬 `flyway_schema_history` 表，並開啟 `.validateMigrationNaming(true)` 做引擎層雙重把關。
3. **第三層（Spring Boot 初始化順序保證與 CI 測試）**：透過 `FlywayMigrationInitializer` 搭配 `@Import(DatabaseInitializationDependencyConfigurer.class)`，讓 Spring Boot 的 `FlywayMigrationInitializerDatabaseInitializerDetector` 保證所有模組 Schema 遷移一定先於 JPA `EntityManagerFactory` 或 `@DependsOnDatabaseInitialization` Bean 完成；同時由 `ModuleArchitectureTest#everyDiscoveredDomainModuleHasFlywayMigrationResources`（呼叫 `ModuleFlywayConfiguration.hasValidMigrationForModule`）在 CI 驗證每個動態發現的領域模組皆至少提供一份合法的 `V*__*.sql` 或 `R__*.sql`（支援純 `R__` 模組），並由整合測試確認每個模組皆有成功的 migration 執行紀錄。

> **現行剩餘低嚴重度限制（見 [p0a-batch1-acceptance.md](../qa/p0a-batch1-acceptance.md) 第三節）**：
> - **`B8`（低）**：除 `db/migration/` 根目錄與 `db/migrations/` 複數目錄外，其他任意拼錯的目錄路徑（例如 `db/migraton/`）仍可能被靜默略過；後續可視需要於建置期掃描所有 `.sql` 資源加以收斂。
> - **`B9`（低）**：若日後引入的第三方 JAR 套件自帶 `db/migration` 資源，可能觸發驗證導致應用程式無法啟動；目前專案無此類依賴，新增第三方依賴時須留意啟動錯誤。

### 3. 動態模組探索＋白名單式跨模組邊界強制把關（ArchUnit + Spring Modulith）

在 `mercato-core/arch-tests` 中透過 `ModuleBoundaryRules` 與 `ModuleArchitectureTest` 實施雙重靜態驗證，任何違規皆導致 CI 建置失敗：

- **動態探索領域模組**：`ModuleBoundaryRules.discoverDomainModules(...)` 自動掃描 `io.github.<user>.mercato.*` 下排除 `libs`、`app`、`arch` 後的所有頂層套件，並驗證涵蓋 7 個基準模組（`BASELINE_DOMAIN_MODULES`）。未來新增第 8 個模組（例如 `promotion`）時不需手動修改測試清單即可自動納入約束。
- **跨模組僅允許存取 `<module>.api..` 白名單**：`onlyApiPackageMayBeAccessedFromOutsideModule` 禁止任何外部模組依賴目標模組的根套件、`internal..` 或任何非 `api..` 子套件；配合 Spring Modulith（2.2.0）要求子套件明確標註 `@NamedInterface("api")` 才對外暴露。
- **`libs` 嚴格白名單**：`libsMustOnlyDependOnLibsAndExternalClasses` 僅允許 `libs..` 依賴其他 `libs..` 或外部函式庫，徹底阻斷共用技術庫反向依賴任何既有或未來領域模組與 `app`。
- **防循環依賴與 API 洩漏**：`noCyclesBetweenDomainModules` 禁止領域模組間形成依賴環；`domainApiMustNotDependOnInternal` 禁止任何模組的 `api..` 套件引用或洩漏 `internal..` 型別。例如第 9 項的孤兒預留清理（Orphan Reservation Sweeper）由 `inventory` 執行，反查訂單的介面定義在 `inventory.api`、由 `ordering` 實作，編譯期相依仍是 `ordering` → `inventory.api` 單向，不形成循環（見 [ADR-0005](ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md)）。
- **Negative Fixture 自我驗證**：`ModuleArchitectureTest` 內建三組違規夾具測試（跨模組存取 `internal`、跨模組存取模組根套件、假想第 8 模組被 `libs` 反向依賴），確保規則本身不會因重構而意外失效。

### 4. 多賣家資料模型預留（`seller_id` 與 `checkout_id`）

即使 P0 僅以單一自營賣家（如 `sel_self_operated`）上線，核心資料模型從第一版即採多賣家友善設計：

- **賣家維度內建**：商品規格（`catalog`）、庫存（`inventory`）與訂單（`ordering`）皆顯式攜帶 `seller_id`。
- **結帳與訂單分離**：維持「一次結帳（`checkout_id`）、一次付款；每個賣家各一張訂單（`order_id`）」的關聯結構。付款紀錄與冪等鎖定綁定在 `checkout_id`，而非單一 `order_id`，使 P2 啟用多賣家拆單時不需改造金流核心模型。

### 5. 跨模組交易型審計邊界（P0a 批次二第 4 項）

為滿足後台管理操作的合規稽核需求，同時嚴格維持 Schema-per-Module 與 `.api` 白名單邊界，跨模組審計採以下設計：

- **資料所有權與不可竄改保護**：`iam` 模組獨佔擁有 `mercato_iam.audit_logs`，並於 PostgreSQL 資料庫層建立觸發器強制 append-only，明確阻擋 **`UPDATE`、`DELETE` 與 `TRUNCATE`**（防範應用程式與一般資料庫使用者誤改、刪除或清空；此機制針對應用與 DB 使用者層級，不防範資料庫管理者／DBA superuser）。其他模組嚴禁直接存取 `mercato_iam` Schema，僅能透過 `iam.api`（標註 `@NamedInterface("api")`）對外暴露的 `AuditLogWriter` 介面寫入。
- **成功異動（`AuditLogWriter.recordSuccess(...)`）**：宣告 `Propagation.MANDATORY`，強制加入呼叫方業務寫入的本地 ACID 交易，確保後台業務異動與審計紀錄原子提交或共同回滾——既不會發生業務成功卻漏記審計，也不會在業務失敗回滾後殘留虛假的成功紀錄。
- **拒絕操作（`AuditLogWriter.recordDenied(...)`）與未登入區隔**：已登入者被拒絕的後台操作（`403` 權限不足、`404` 資源不存在或無權存取、`409` 業務規則／狀態拒絕）透過宣告 `Propagation.REQUIRES_NEW` 的 `AuditLogWriter.recordDenied(...)` 獨立寫入 `DENIED` 審計紀錄，確保在無外層交易（如 `403` `AccessDeniedHandler`）或外層交易回滾（如 `409`）的情況下仍能獨立落盤（若審計寫入本身失敗，仍維持拒絕回應並告警）；未登入或 Token 無效的 `401` 則僅寫入結構化日誌與指標，不寫入審計表。

---

## 放棄的方案與取捨理由（Alternatives Considered & Rejected）

| 放棄方案 | 放棄理由 |
| :--- | :--- |
| **所有模組共用 PostgreSQL `public` Schema，僅用資料表前綴區分** | 無法從資料庫層阻擋跨領域外鍵與 `JOIN`，且所有模組共用同一張 `flyway_schema_history` 會造成版本號衝突與回滾困難，P2 拆分服務時需重構大量跨表查詢。 |
| **P0 即建立 7 個獨立 PostgreSQL 執行個體（Database-per-Service）** | 本機 Docker Compose 記憶體與啟動時間劇增，CI 與開發體驗沉重；Schema-per-Module 已具備同等邏輯隔離度，且未來搬遷單一 Schema 至獨立資料庫實例僅需 `pg_dump --schema` 與更換連線字串。 |
| **僅靠 Code Review 與文件約定模組邊界** | 人工審查無法保證涵蓋每次重構與間接傳遞依賴，且無法驗證新增模組是否漏掉邊界規則。ArchUnit + Spring Modulith 能在秒級 CI 內提供確定性攔截。 |
| **黑名單式依賴檢查（只禁止 `..internal..`）** | 開發者若將 Repository 或 Entity 放在模組根套件或新建 `infra` 子套件即可繞過檢查。白名單（只開放 `.api..` 與 `libs` 白名單）才能真正封堵隱性洩漏。 |
| **P0 先不加 `seller_id` 與 `checkout_id`，等 P2 再做資料庫遷移** | 付款與訂單的一對一假設會滲透到所有狀態機、事件信封與對帳邏輯，事後拆為一對多屬於破壞性重構；預留兩個欄位成本極低但長期收益極高。 |

---

## 影響與約束（Consequences & Guardrails）

### 正向影響

- 單一應用部署下仍保有微服務等級的資料與介面邊界，P2 拆分任一模組時無需解開跨 Schema `JOIN` 或重寫資料庫遷移歷史。
- 新加入的領域模組與資料庫遷移腳本會自動受到 ArchUnit、Spring Modulith 與三層 Flyway 驗證保護，不會因遺漏手動註冊而成為監管盲區。
- P0 階段即可直接驗證與 P2 多賣家架構一致的 `checkout_id` 事件排序與金流綁定語意。

### 成本與約束

- 跨模組查詢（例如後台組合訂單與商品摘要）無法直接做 SQL `JOIN`，必須透過公開 `.api..` 介面查詢、事件快照（Snapshot，如訂單保存下單當下的價格與品名）或專屬 Read Model 處理。
- 每個領域模組必須維護自己的 `db/migration/<module>/V*__*.sql` 與 `api` 邊界 DTO，初期樣板程式碼（Boilerplate）略多。
- `libs/*` 的任何 PR 都必須嚴格遵守「零領域知識」原則，防止成為變相的跨模組耦合通道。

---

## 驗證方式與重新評估門檻（Verification & Revisit Triggers）

### 驗證方式

- **CI 強制門檻**：主幹推送與 PR 均執行後端驗證，只有確認差異非空且僅涉及 `docs/`、`mercato-web/` 或根目錄 `*.md` 的 PR 可略過。CI 依 JUnit `keycloak` 標籤分兩組平行執行，普通組涵蓋 `ModuleArchitectureTest` 全部規則、Spring Modulith `ApplicationModules.of(MercatoApplication.class).verify()` 與三組負向違規夾具測試。本機仍可在 `mercato-core/` 執行 `./mvnw verify` 跑全部測試。
- **啟動驗證**：執行整合測試時驗證 `ModuleFlywayConfiguration` 自動建立 7 個 `mercato_*` Schema（以及 `mercato_outbox`）與各自獨立的 `flyway_schema_history`，且在 JPA 初始化前完成；同時驗證 `db/migration/` 根目錄檔案與 `db/migrations/` 複數目錄於展開式 Classpath 與 `jar:nested:` 情境皆會快速失敗。
- **人工與批次驗收（P0a 第 1、4 項）**：於 `p0a-test-plan.md` 第六節驗證「故意寫入跨模組違規，建置必須失敗」；並於 P0a 第 4 項驗證 `mercato_iam.audit_logs` 的 append-only 觸發器阻擋 `UPDATE`／`DELETE`／`TRUNCATE`、`AuditLogWriter.recordSuccess` 與業務交易同提交／同回滾，以及已登入者 `403`／`404`／`409` 透過 `AuditLogWriter.recordDenied` 獨立落盤（未登入 `401` 僅寫日誌與指標）。

### 重新評估門檻

- **獨立資料庫實體化**：當單一模組在 P0b/P2 出現明顯的連線池競爭、I/O 瓶頸或獨立備份／擴縮容需求時，將對應的 `mercato_<module>` Schema 遷出為獨立 PostgreSQL 實例（見 [ADR-0002](ADR-0002-modular-monolith-first-and-split-criteria.md)）。
- **跨模組讀取效能瓶頸**：若後台複合查詢因禁止跨 Schema `JOIN` 造成過多跨模組往返且無法以事件快照滿足，應引入 CQRS 專用 Read Model 或 OpenSearch 索引，而非放寬跨 Schema `JOIN` 禁令。
- **PostgreSQL 權限硬化**：進入 Staging / Production（P2 AWS 演練）時，應進一步為各模組配置獨立 DB Role，在資料庫權限層面強制限制每個模組僅能讀寫自家 Schema。
