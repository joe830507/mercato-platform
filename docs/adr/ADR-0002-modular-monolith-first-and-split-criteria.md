# ADR-0002：模組化單體起步與微服務拆分觸發條件

- **狀態**：Accepted
- **日期**：2026-12-27
- **對應版本 / 階段**：`mercato` v1.3 / P0a（起步架構）與 P2（首次拆分）
- **相關文件**：
  - [mercato.md](../mercato.md)（第二、三、六、九、十節）
  - [p0a-test-plan.md](../p0a-test-plan.md)（第六節）
  - [ADR-0001：統一命名規範、Schema-per-Module 與邊界強制把關](ADR-0001-naming-schema-per-module-and-boundary-enforcement.md)
  - [ADR-0004：Transactional Outbox、Idempotent Inbox 與 EventPublisher 抽象](ADR-0004-transactional-outbox-and-event-publisher-abstraction.md)
  - 實作參照：`mercato-core/pom.xml`、`.github/workflows/ci.yml`

---

## 背景與問題（Context）

電商平台常被當作微服務架構的經典範例，但直接從第 1 天就把 `iam`、`catalog`、`search`、`cart`、`inventory`、`ordering`、`payment` 與 `gateway` 拆成 8 個獨立微服務，對單人或小團隊開發與驗證核心交易正確性會造成嚴重拖累：

1. **分散式複雜度過早介入**：在領域邊界與狀態機尚未收斂前引入跨服務網路呼叫、服務探索、分散式追蹤與多 Repo CI，會把大量時間耗在基礎設施排錯而非交易一致性本身。
2. **交易故障演練成本高昂**：P0a 的核心目標是讓 16 個失敗情境（含併發競態、當機中斷、亂序重送）在 CI 連續 20 次穩定通過。若一開始就綁定 Kafka 與 8 個容器服務，本機與 CI 執行時間及環境不穩定度將大幅上升。
3. **反向極端的風險**：若因此退回「沒有邊界的傳統大單體」，程式碼與資料表很快就會交織成難以拆分的泥球（Big Ball of Mud），使未來的服務拆分與技術棧演進變成空談。

同時，在技術棧選型上，專案需兼顧長期維護性與現代 Java 生態一致性，避免新舊函式庫混用（特別是 Jackson 2 與 Jackson 3 並存導致的序列化設定分裂）。

---

## 決策（Decision）

### 1. P0 採用「模組化單體（Modular Monolith）」單一部署形態

- **結構設計**：`mercato-core` 採 Maven 多模組架構，切分為 7 個領域模組（`modules/iam`、`catalog`、`search`、`cart`、`inventory`、`ordering`、`payment`）、4 個純技術共用庫（`libs/*`）、1 個啟動組裝模組（`app`）與 1 個架構測試模組（`arch-tests`），打包為單一 Spring Boot 應用部署。
- **微服務就緒邊界**：雖然同行程部署，但邊界依 [ADR-0001](ADR-0001-naming-schema-per-module-and-boundary-enforcement.md)（獨立 Schema、`.api..` 白名單、ArchUnit + Spring Modulith）與 [ADR-0004](ADR-0004-transactional-outbox-and-event-publisher-abstraction.md)（Transactional Outbox + `EventPublisher` 抽象）嚴格隔離，確保每個模組都具備「抽離成獨立進程」的結構條件。
- **演進節奏**：「全保留、排優先序」——P0a 專注於單體內達成 16 個交易失敗情境；P0b 加入 OpenSearch 並執行百萬筆 SKU 與高併發壓測；P1 補齊前後台與 Stripe 展示；直到 **P2 才依據實際壓測數據**拆出第一個獨立微服務並導入 Kafka/Redpanda；P3 以後才逐步開啟 Go、Node.js、Python 異質語言服務。

### 2. 核心技術棧鎖定 Java 25 LTS + Spring Boot 4.2.x（Jackson 3）

- **執行環境與框架**：以 Java 25 LTS（`maven.compiler.release=25`）搭配 Spring Boot 4.2.x（現行 `4.2.1`），受惠於虛擬執行緒（Virtual Threads）、Record／Pattern Matching 與現代 Spring 生態支援。
- **統一 JSON 引擎為 Jackson 3（`tools.jackson.*`）**：為避免 Spring Boot 4 預設的 Jackson 3 與第三方套件帶入的舊版 Jackson 2 產生雙重 ObjectMapper 與註解失效問題，透過兩層自動化門檻強制封鎖：
  1. `mercato-core/pom.xml` 的 `maven-enforcer-plugin` 明確禁止 `com.fasterxml.jackson.core:jackson-databind` 與 `com.fasterxml.jackson.core:jackson-core`（註：`com.fasterxml.jackson.core:jackson-annotations` 為 Jackson 3 官方沿用套件，明確豁免）。
  2. `.github/workflows/ci.yml` 在後端驗證的普通組執行 `./mvnw -B -DexcludedGroups=keycloak verify dependency:tree`，並以 `grep` 檢查所有模組的依賴樹，避免傳遞依賴帶入 Jackson 2 核心套件。

### 3. P2 拆分第一個獨立服務的量化觸發條件（初始假設，待 P0b 壓測數據校準）

服務拆分不憑直覺，必須由 P0b 壓測數據或明確的系統瓶頸驅動。下表各項量化數值皆為**初始假設，待 P0b 壓測數據校準**；當校準後的任一門檻成立時，於 P2 優先將瓶頸模組（預期首選為 `inventory` 或 `search`）拆出為獨立服務（命名加上 `-service` 後綴，例如 `inventory-service`、`search-service`）：

| 維度 | 量化觸發門檻（初始假設，待 P0b 壓測數據校準） | 典型候選模組 |
| :--- | :--- | :--- |
| **熱點資源隔離（Noisy Neighbor）** | 單一熱點搶購（1,000 併發搶單一 SKU）壓測時，造成非搶購商品結帳 p95 延遲劣化超過 **25%**，或一般結帳 p95 突破 **800 ms** 目標 | `inventory` |
| **資料庫連線池與鎖競爭** | 目標模組在尖峰壓測期間長期佔用共用 DB 連線池超過 **50%**，或鎖等待時間佔該模組交易延遲超過 **30%**，導致其他領域查詢出現連線池排隊 | `inventory`、`ordering` |
| **獨立擴縮容需求（讀寫極端不對稱）** | 搜尋與商品瀏覽流量與下單寫入流量比超過 **20:1**，且 100 萬筆 SKU 搜尋在尖峰負載下造成單體 CPU / GC 停頓影響交易 p95，需要獨立水平擴展讀取節點 | `search` |
| **事件吞吐與非同步解耦** | Outbox DB Polling 延遲 p95 超過 **2 秒**、或單體內非同步事件消費開始回壓主資料庫 IOPS（超過 **30%**），需要導入 Kafka/Redpanda 與獨立消費者群組 | 跨模組事件匯流排（搭配 `inventory` / `search`） |
| **異質技術棧硬邊界** | 業務需求明確需要非 JVM 生態優勢（如高併發長連線 WebSocket、極低記憶體 Webhook 派發、Python ML/風控生態） | P3：`mercato-chat`、`mercato-notifier-go`、`mercato-risk-py` |

**拆分驗收要求**：P2 拆出第一個服務時，必須使用與 P0b 相同的 k6 壓測腳本與硬體規格，產出「拆分前（模組化單體）vs 拆分後（獨立服務 + Kafka）」的延遲、吞吐量與故障隔離對比數據，證明拆分帶來可量化的架構收益。

---

## 放棄的方案與取捨理由（Alternatives Considered & Rejected）

| 放棄方案 | 放棄理由 |
| :--- | :--- |
| **從 P0a 就直接拆成 8 個獨立微服務（含 Kafka、API Gateway、多 Repo）** | 在領域模型與狀態機尚未驗證前就引入網路分區、分散式事務除錯與 8 套啟動生命週期，會大幅拖慢核心交易正確性的迭代速度，且在沒有壓測基準前無法判斷切分粒度是否合理。 |
| **無邊界傳統大單體（單一 Maven 模組、共用 Service/Repository）** | 初期看似最快，但幾週內就會累積大量跨領域直接呼叫與跨表 `JOIN`，導致 P2 幾乎不可能拆出服務，也無法作為架構設計能力的有效證明。 |
| **採用舊版 Java 17 / Spring Boot 3.x（Jackson 2）** | 本專案定位為長期演練與技術展示平台，直接採用 Java 25 LTS 與 Spring Boot 4.2.x 可對齊最新 LTS 生態，並透過 Enforcer 與 CI 門檻一次性解決 Jackson 3 過渡期的依賴污染問題。 |
| **依「程式碼行數」或「感覺模組變大」決定何時拆分** | 程式碼量不等於執行期瓶頸；拆分服務會帶來序列化、網路延遲與維運成本，必須以可量測的效能、隔離度或團隊／技術邊界指標為依據。 |

---

## 影響與約束（Consequences & Guardrails）

### 正向影響

- **極快的回饋迴圈**：P0a 本機只需 PostgreSQL、Redis、Keycloak 與 Grafana LGTM 即可一個指令啟動，16 個交易失敗情境能在單一 JVM + Testcontainers 內快速且穩定地重複驗證。
- **低成本演化能力**：當 P2 決定拆出 `inventory` 或 `search` 時，由於 Schema、API 契約與 Outbox 事件信封皆已就緒，只需將該 Maven 模組改為獨立 Spring Boot 啟動模組、替換 `EventPublisher` 為 Kafka 實作並改為跨服務 HTTP/事件呼叫即可。
- **依賴潔淨度高**：Jackson 3 與 Java 25 版本約束由建置工具強制執行，避免開發中期才爆發難以排查的序列化不相容問題。

### 成本與約束

- **單體內跨模組呼叫的紀律**：即使同在一個 JVM 內，仍嚴禁跨模組共用同一個資料庫交易來偷懶（特別是跨 Schema 寫入），必須遵守 [ADR-0004](ADR-0004-transactional-outbox-and-event-publisher-abstraction.md) 與 [ADR-0005](ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md) 的非同步最終一致性與明確仲裁邊界，否則未來拆服務時會破壞交易語意。
- **前沿版本的生態適配**：Spring Boot 4.2.x 與 Jackson 3 較新，引入任何新第三方 Starter（如 OpenAPI、OTel、Testcontainers）前必須確認相容性並通過 Enforcer 檢查。

---

## 驗證方式與重新評估門檻（Verification & Revisit Triggers）

### 驗證方式

- **編譯與依賴門檻**：`./mvnw -B verify dependency:tree` 強制檢查 Java 25、禁止 Jackson 2 核心依賴，並通過全部 ArchUnit 與 Spring Modulith 邊界測試。
- **P0b 基準壓測**：依 [mercato.md](../mercato.md) 第十節目標建立基準數據——100 萬筆 SKU 搜尋 p95 < 300 ms、200 RPS（80/20 分佈）結帳 p95 < 800 ms、1,000 併發搶單一熱點不超賣且不拖垮其他商品下單，並於報告註明硬體規格。

### 重新評估門檻

- **觸發 P2 拆分**：當 P0b 壓測報告顯示上述任一量化門檻被觸發，或進入 P2 平台化階段需要展示多服務協作與 AWS ECS/MSK 演練時，正式啟動第一個服務拆分並撰寫對應的拆分對比 ADR。
- **第三方套件相容性阻礙**：若某關鍵 P1/P2 整合套件（如特定雲端 SDK）尚未支援 Spring Boot 4.2 / Jackson 3 且無法透過隔離模組解決，須重新評估該整合方式（例如改用標準 HTTP Client 或獨立服務隔離），而非回退整個核心平台的 Jackson 3 規範。
