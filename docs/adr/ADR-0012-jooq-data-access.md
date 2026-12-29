# ADR-0012：資料存取採用 jOOQ

- **狀態**：Proposed
- **日期**：2026-12-30
- **對應版本 / 階段**：`mercato` v1.5.1 / P0（先套用 iam 模組）
- **相關文件**：
  - [ADR-0001：Schema-per-Module 與邊界把關](ADR-0001-naming-schema-per-module-and-boundary-enforcement.md)
  - 試做紀錄：分支 `spike/jooq-poc` 的 `docs/spikes/jooq-poc.md`（不合併）

---

## 背景與問題（Context）

目前的 SQL 都是手寫字串，欄位名、型別與動態條件的錯誤要到執行時才會發現。後台查詢的篩選條件會越來越多，需要編譯期檢查，但不能失去對 SQL 與鎖的控制。

---

## 決策（Decision）

1. **採用 jOOQ 開源版**，版本由 Spring Boot BOM 管理，不自行指定。
2. **產生的程式碼進版控**，放在 `<module>.internal.jooq`。各模組的 `JooqCodegenTest` 用 Testcontainers 執行 migration、重新產生，與版控內容不同就失敗。
3. **禁用 JPA 與 Hibernate ORM**。Hibernate Validator 不受影響。

### 使用規則

- 一般查詢與動態條件用 jOOQ。
- 複雜 SQL 手寫較清楚時，可用 `JdbcClient`。
- 兩者共用同一個 Spring 交易。交易邊界一律由 Spring 管理，不使用 jOOQ 的 `transaction(...)`。
- 既有程式不必改寫。
- `internal/jooq` 只放產生的類別，不可手改；重新產生時會刪除其他檔案。

### 版本限制

| 項目 | 限制 |
| :--- | :--- |
| PostgreSQL | jOOQ 3.21 開源版最低支援 **18**（[支援表](https://www.jooq.org/download/support-matrix)），資料庫不可降版 |
| Java | 開源版 3.21 以 Java 21 為基準。[支援表](https://www.jooq.org/download/support-matrix-jdk)的 Java 25 欄只列 3.22，因此以本專案的建置與測試結果為準 |
| 升級 | Spring Boot 升級可能帶來新的 jOOQ 次版本：先核對支援表，再重新產生所有模組 |

### 重新產生

改了 migration 後，在 `mercato-core` 執行（需要 Docker），並提交結果：

```sh
./mvnw -pl modules/iam -am test -Dtest=JooqCodegenTest -Dsurefire.failIfNoSpecifiedTests=false -Djooq.regenerate=true
```

PowerShell 要把每個 `-D` 參數加上引號。

### 新模組套用

1. `pom.xml` 加 `spring-boot-starter-jooq`；測試相依需有 `mercato-test-support`。
2. 仿照 iam 新增 `JooqCodegenTest`，填模組名與欄位設定（例如列舉）。`TIMESTAMPTZ` 已統一對應 `Instant`。
3. 執行重新產生並提交。架構測試會自動涵蓋。

---

## 放棄的方案與取捨理由（Alternatives Considered & Rejected）

| 放棄方案 | 放棄理由 |
| :--- | :--- |
| **只用 `JdbcClient`** | SQL 好讀，但動態條件要拼字串，型別錯誤到執行時才發現；試做時手寫版就漏了 `::text[]`。 |
| **JPA / Hibernate** | 實際執行的 SQL、鎖與寫入時機不直觀，而本專案依賴條件式更新與明確的鎖順序。 |
| **每次建置都產生，不進版控** | 連編譯都需要 Docker；試做時每個模組的打包時間約多 4 秒。 |
| **用 Maven 外掛產生** | enforcer 只檢查專案相依，不檢查外掛的相依，會漏掉 Jackson 2 等禁用項目。 |

---

## 影響與約束（Consequences & Guardrails）

- 改 migration 就要重新產生並提交，PR 會多出產生的檔案（GitHub 預設收合）。
- 產生的類別等於資料表結構，只有自己模組的 `internal` 套件可以使用。
- `JSONB` 對應 `org.jooq.JSONB`，只包著字串，需自行用 Jackson 轉換。
- `TIMESTAMPTZ` 只到微秒，寫入前仍要由應用程式截斷。

---

## 驗證方式與重新評估門檻（Verification & Revisit Triggers）

### 驗證方式

| 規則 | 把關方式 |
| :--- | :--- |
| 產生的程式碼未過期 | 各模組的 `JooqCodegenTest` |
| 只在自己模組的 `internal` 使用、只放在 `internal.jooq` | `ModuleArchitectureTest` |
| 沒有 JPA / Hibernate ORM | Maven enforcer，`validate` 階段即失敗 |
| 與 `JdbcClient` 共用交易 | `IamSecurityAndAuditIntegrationTest` |

### 重新評估門檻

- Spring Boot 管理的 jOOQ 開源版不再支援專案使用的 PostgreSQL 或 Java 版本。
- 產生與比對讓 CI 明顯變慢（試做估計每個模組約多 3 秒）。
