# `mercato` 分散式電商平台 — 整體架構設計與演練藍圖

> **文件用途**：作為跨階段技術架構演練、需求收斂與與其他 AI 模型／工程師討論的單一事實來源（SSOT）。
> **專案定位**：純技術架構演練與作品集（對標亞馬遜等級的綜合型電商複雜度，暫不考量商業商標與 `.com` 網域）。
> **專案代號**：`mercato`
> **Repo**：`mercato-platform`（單一 repo，目錄結構見第二節）
> **版本**：v1.5.1（2026-12-28），P0a＋P0b 架構定稿，P0a 第一批已完成，第二批開發中。
> **技術重點**：後端與系統架構。深度放在交易正確性、高併發、故障復原與架構取捨。

## 一、命名規範與工程邊界原則

* **對內專案代號**：統一採用 `mercato`（義大利文「市集」，簡短、純小寫、品類中立，適合做為所有基礎設施與套件前綴）。

* **全系統命名階層**：

| 層級 | 命名規則範例 | 設計重點 | 
| ----- | ----- | ----- | 
| **Java Package / Maven Group** | `io.github.<user>.mercato.<domain>` | 統一根套件，避免過度依賴 `core`、`common` 大雜燴 | 
| **模組（P0 為單體內模組）** | `iam`、`catalog`、`search`、`cart`、`inventory`、`ordering`、`payment` | 以純領域名詞（Bounded Context）切分；P2 拆成獨立服務時才加 `-service` 後綴 | 
| **API 路徑** | `/api/v1/<資源>`、後台 `/api/v1/admin/<資源>` | 業務與後台 API 都帶版本號；健康檢查維持 `/actuator/health/**` |
| **Kafka Topic** | `mercato.<domain>.events.v1`、`mercato.<domain>.commands.v1`、`mercato.<domain>.events.v1.dlq.<consumer>` | 用 `專案.領域.事件.版本` 隔離環境與演進版本 | 
| **Redis Key** | `mercato:inv:sku:{skuId}:soldout`、`mercato:ratelimit:{scope}:{id}` | 冒號分層加固定前綴；Redis 只做限流與售罄短快取，庫存與冪等鍵的真相都在 PostgreSQL | 
| **資料庫 Schema** | `mercato_iam`、`mercato_catalog`、`mercato_search`、`mercato_cart`、`mercato_inventory`、`mercato_ordering`、`mercato_payment`；基礎設施用 `mercato_outbox` | Schema-per-Module，禁止跨 Schema 外鍵與 `JOIN` | 
| **容器與 K8s Namespace** | `ghcr.io/<user>/mercato-core:0.1.0`、`mercato-local` / `mercato-staging` | 本機與部署環境一目了然 | 

## 二、Repo 策略

### 目前結構（P0）

所有內容都放在單一 repo `mercato-platform`：

```
mercato-platform/
├── docs/
│   ├── mercato.md                    # 本文件
│   └── adr/                          # 架構決策紀錄
├── mercato-core/                     # Java 後端（結構見第六節）
├── mercato-web/                      # TypeScript 前端工作區（目前只有 apps/admin、packages/api-client）
└── mercato-infra/
    └── local/                        # 本機 Docker Compose
```

### 長期演進：拆成多個 Repo

採用 **Hybrid（混合型）** 策略：核心 Java 後端維持 Monorepo 以便原子性修改與整合測試，硬邊界（基礎設施、前端、異質語言服務、壓測）獨立成各自 Repo。

> 這是**完整演進藍圖**，不代表現在就要建立。是否改用 GitHub Organization 並拆成多個 Repo，等 P1 以後真的有需要再決定。

```
github.com/mercato-platform/
├── .github                  # Org 門面：總架構圖、系統邊界說明、各 Repo 導覽與 ADR 索引
├── mercato-core             # 【主力 Java】核心電商交易 Monorepo（Maven 多模組 + 共用技術 Starter）
├── mercato-web              # 【TypeScript 前端工作區】
│   ├── apps/storefront      #   Nuxt（買家前台：SSG/ISR/SSR/CSR 混合渲染 + 嵌入式客服視窗）
│   ├── apps/admin           #   React + Vite SPA（商品/訂單後台 + 客服專員工作台）
│   └── packages/
│       ├── api-client       #   由 OpenAPI 產生的共用 TS 型別與 HTTP client
│       └── design-tokens    #   平台無關的 CSS Variables / 色票 / 間距 Token
├── mercato-chat             # 【Node.js + TS】即時客服聊天與 WebSocket 長連線服務
├── mercato-notifier-go      # 【Go】高可靠對外 Webhook 派發器（HMAC、退避重試、SSRF 防護）
├── mercato-risk-py          # 【Python】非同步風控評分（規則/異常偵測）與推薦系統
├── mercato-contracts        # （P3 以後獨立，之前放在 mercato-core/contracts）語言無關契約：OpenAPI + AsyncAPI + JSON Schema
├── mercato-infra            # 【雙軌制】local/ (Docker Compose) + aws/ (Terraform / CDK)
└── mercato-loadtest         # k6 壓測腳本（HTTP 搶購併發 + WebSocket 長連線壓測）

```

## 三、技術棧與階段路線圖

### 階段劃分

採「**全保留、排優先序**」原則。**P0 達標前，不開其他語言的服務。**

| 階段 | 範圍 | 完成條件（DoD） |
| ----- | ----- | ----- |
| **P0a 交易核心** | 商品、購物車、庫存、結帳、付款（假金流）、訂單、後台 API；模組化單體部署，不用 Kafka 與 OpenSearch | 第十節的 16 個失敗情境全部在 CI 自動執行，連續 20 次通過 |
| **P0b 驗證** | OpenSearch、百萬筆商品規格搜尋、壓測、故障演練 | 達到第十節的效能目標，產出壓測報告與 ADR |
| **P1 展示** | 精簡買家前台（Nuxt）與後台（React）、Stripe 測試模式 | 線上可走完下單到出貨；展示環境 1 萬至 5 萬筆商品規格 |
| **P2 平台化** | 多賣家入駐、拆單、退換貨與部分退款；拆出第一個服務並導入 Kafka／Redpanda；AWS 演練 | 拆分前後有壓測數據比較；雲端演練完即 `destroy` |
| **P3 以後** | Go Webhook → Node.js 即時客服 → Python 風控與推薦 | 每次只開一項，完成後才開下一項 |

> **IAM 後台畫面提前**（owner 決定）：帳號、角色與審計的後台畫面不等 P1，與 P0 後端並行開發，放在 [`mercato-web/`](../mercato-web/README.md)。買家前台與商品／訂單後台仍屬 P1；上表各階段的完成條件不變。技術與登入決策見 [ADR-0013](adr/ADR-0013-admin-frontend-stack-and-browser-auth.md)。

### P0 技術棧

| 類別 | 選型 | 備註 |
| ----- | ----- | ----- |
| **語言與框架** | Java 25 LTS＋Spring Boot 4.2.x、Maven 多模組 | 相容性以實際建置與測試通過為準 |
| **JSON** | Jackson 3（`tools.jackson.*`） | 用 `dependency:tree` 攔截 2.x 的 `jackson-databind` 與 `jackson-core`；`jackson-annotations` 為官方沿用，不在此限 |
| **模組邊界** | Spring Modulith＋ArchUnit | 違規時 CI 失敗 |
| **資料庫** | PostgreSQL 18.7＋Flyway | 每個模組有獨立 Schema 與 migration 路徑 |
| **資料存取** | jOOQ＋`JdbcClient` | 禁用 JPA／Hibernate，由 Maven enforcer 攔截；使用規則見 [ADR-0012](adr/ADR-0012-jooq-data-access.md) |
| **搜尋** | P0a：PostgreSQL 索引；P0b：OpenSearch | 兩者以同一份資料集比較，寫入 ADR-0006 |
| **快取** | Redis | 只做限流與售罄短快取（短快取等 P0b 壓測後決定） |
| **身份驗證** | Keycloak | 買家與員工分開管理 |
| **金流** | P0a：可注入故障的 Mock PSP；P1：Stripe 測試模式 | 共用 `PaymentGateway` 介面 |
| **可觀測性** | OpenTelemetry＋Grafana LGTM | 以 `order_id`、`checkout_id` 串聯追蹤 |
| **測試** | Testcontainers、k6、Toxiproxy | 時間相關測試使用可注入的 `Clock`，不靠 `Thread.sleep`；業務條件 SQL 禁止直接用 `NOW()`／`CURRENT_TIMESTAMP`，時間由應用層傳入 |

### P3 以後各服務的最小完成定義

| Repo | 語言 | 關鍵 DoD |
| ----- | ----- | ----- |
| `mercato-notifier-go` | Go | HMAC-SHA256 簽章、指數退避＋Jitter、失敗分類（4xx vs 5xx/429）、重試預算上限、DLQ 重放、阻擋私有網段與 IMDS 的 SSRF 防護 |
| `mercato-chat` | Node.js＋TypeScript | 多實例（2+）下正常收發；斷線重連後可依 `seqId` 補齊漏訊 |
| `mercato-risk-py` | Python | 風控評分與推薦；風控停機不拖垮主結帳流程（驗證 Fail-Open／Fail-Closed） |

## 四、前端 SEO、混合渲染與跨端設計（P1）

> P1 先做能走完下單到出貨的精簡版。客服工作台與嵌入式客服視窗隨 `mercato-chat` 延到 P3 以後。

### 1. 買家前台 `apps/storefront`（Nuxt）逐頁渲染策略

| 頁面類型 | 渲染模式 | 說明 | 
| ----- | ----- | ----- | 
| **首頁、活動頁、說明中心、條款頁** | **SSG / ISR** | 異動頻率低，靜態化放 CDN 擋尖峰流量 | 
| **商品詳情頁（PDP）** | **ISR / SWR + 局部 CSR** | 標題、規格、評論摘要、`JSON-LD`（Product Schema）由伺服器輸出；即時庫存、個人價／折價券、購物車數量改走前端 API | 
| **分類頁 / 搜尋結果頁（PLP）** | **SSR（短快取）** | 吐出可索引 HTML；深層交叉篩選需搭配 `canonical` / `robots` 控管爬蟲預算 | 
| **購物車、結帳、會員中心、訂單追蹤** | **CSR（SPA）** | 私人且即時狀態，無 SEO 需求，不消耗 SSR 伺服器 CPU | 

* **快取失效亮點**：商品異動時由 `mercato-core` 發布 `mercato.catalog.events.v1`（P2 導入 Kafka 前，由 Outbox Relay 直接呼叫 Webhook），觸發 Nuxt On-Demand ISR / CDN Purge Webhook 精準更新單頁。

* **定位原則**：Nuxt Nitro 僅做薄層展示端 BFF，商業邏輯與價格／庫存計算一律留在 `mercato-core`。

### 2. 管理後台 `apps/admin`（React + TypeScript + Vite SPA）

* **資料與表單**：採用 TanStack Query（伺服器快取、分頁、樂觀更新）＋ React Hook Form + Zod。

* **亮點模組（P3 以後）**：內建**客服專員工作台**，實戰 WebSocket 連線生命週期、重連退避、未讀同步、虛擬捲動列表與右側即時訂單上下文查詢。

## 五、AWS 雲端架構與 SAP-C03 對齊（雙軌制 FinOps，P2 開始）

### 雙軌制原則

* **`mercato-infra/local/`**：Docker Compose。P0a 只放 PostgreSQL、Redis、Keycloak、Grafana LGTM；P0b 加入 OpenSearch；P2 加入 Kafka/Redpanda，MinIO 與 LocalStack 視需要加入。平常 90% 開發在此進行，零雲端帳單。

* **`mercato-infra/aws/`**：模組化 IaC（預設 Terraform），搭配 **AWS Budgets 帳單告警**，演練／壓測完畢即銷毀。

### SAP-C03 核心領域對照表

| SAP-C03 領域 | `mercato` 具體落地 / 比較實驗 | 
| ----- | ----- | 
| **運算層現代化** | 以 **ECS Fargate** 承載 `storefront`、`mercato-core`、`mercato-chat`、`mercato-notifier-go`；輕量事件（縮圖、對帳匯出、ISR 清除）交給 **AWS Lambda**；以 ADR 比較 ECS vs EKS | 
| **WebSocket 架構權衡** | 主力實作：`ALB + ECS Fargate (Node.js) + ElastiCache (Redis Pub/Sub)`；對照／POC：`API Gateway WebSocket + Lambda + DynamoDB` | 
| **邊緣安全與快取** | `Route 53` → `AWS WAF`（限流與 Bot 防護）→ `CloudFront` → `S3`（啟用 **OAC** 禁止直連） | 
| **網路與成本最佳化** | 嚴格切分 Public / Private App / Isolated Data 子網路；使用 **Gateway VPC Endpoint（S3/DynamoDB）** 與必要 Interface Endpoint 降低 NAT Gateway 費用 | 
| **資料與訊息佇列** | `RDS PostgreSQL (Multi-AZ)` 或 `Aurora`、`DynamoDB`（聊天訊息/冪等鍵）、`SNS + SQS Fan-out / EventBridge` vs `Amazon MSK (Kafka)` | 
| **安全、治理與 DR** | 多帳號概念規劃（AWS Organizations）、ECS Task Role、Secrets Manager、KMS、定義不同服務的 RPO/RTO（Pilot Light / Warm Standby） | 

## 六、`mercato-core`（P0）模組結構與交易設計

P0 採**模組化單體**：邊界依未來可拆分的標準劃清，但打包成單一應用部署。何時拆、先拆哪一塊，由 P0b 的壓測數據決定。

```
mercato-core/
├── pom.xml                           # Parent POM（Java 25 LTS＋Spring Boot 4.2.x）
├── contracts/                        # 語言無關契約（openapi/、asyncapi/、json-schema/）
├── libs/                             # 僅限橫切技術與純契約，禁放業務邏輯
│   ├── event-envelope/               # 標準信封物件、金額與時間型別
│   ├── outbox-core/                  # Outbox 寫入、Relay、EventPublisher 介面（P0 本地 / P2 Kafka）
│   ├── observability-starter/        # 結構化日誌、W3C traceparent 透傳
│   └── test-support/                 # Testcontainers 共用基底、jOOQ 產生與比對
├── modules/                          # 各自持有獨立 DB Schema
│   ├── iam/                          # mercato_iam：使用者資料、賣家、審計紀錄
│   ├── catalog/                      # mercato_catalog：商品、規格（seller_id、price_version）、分類
│   ├── search/                       # mercato_search：P0a 讀 PostgreSQL 索引；P0b 切換 OpenSearch
│   ├── cart/                         # mercato_cart：購物車
│   ├── inventory/                    # mercato_inventory：庫存、預留、庫存流水帳
│   ├── ordering/                     # mercato_ordering：冪等鍵、結帳、訂單、狀態歷程、出貨
│   └── payment/                      # mercato_payment：付款、退款、通知紀錄、對帳報告、Mock PSP
├── app/                              # 單一 Spring Boot 啟動點（組裝模組與背景排程）
└── arch-tests/                       # ArchUnit＋Spring Modulith 邊界測試
```

### 硬邊界規則

1. `modules/*` 之間**禁止依賴彼此的實作**，只能透過公開 API 或事件契約溝通。
2. 禁止跨模組共用 Entity、跨 Schema 外鍵或 `JOIN`。
3. 由 `arch-tests/` 在 CI 自動攔截違規依賴。

### 多賣家資料模型

* 一次結帳、一次付款；每個賣家各一筆訂單。P0 固定一筆自營賣家，P2 才開放拆單。
* 規格、庫存、訂單都帶 `seller_id`；付款綁定 `checkout_id`，不綁單一訂單。

### 訂單狀態

| 目前狀態 | 可轉換到 | 觸發條件 |
| ----- | ----- | ----- |
| 待付款 `PENDING_PAYMENT` | 已付款 `PAID` | 在付款期限或寬限期內確認付款成功 |
| 待付款 | 已逾時 `EXPIRED` | 超過付款期限 `payment_deadline_at`（建單後 15 分鐘），釋放庫存 |
| 待付款 | 已取消 `CANCELLED` | 買家取消，釋放庫存 |
| 已逾時 | 已付款 | 在付款期限內或寬限期（期限後 30 分鐘）內確認付款，且成功重新保留庫存 |
| 已付款 | 備貨中 `PREPARING` | 賣家接單 |
| 已付款、備貨中 | 取消中 `CANCELLING` | 買家或賣家取消；進入時即回補庫存，不可逆 |
| 取消中 | 已取消 | 退款完成（自動或人工） |
| 備貨中 | 已出貨 `SHIPPED` | 填入物流單號 |
| 已出貨 | 已送達 `DELIVERED` | 物流回報或後台確認 |
| 已送達 | 已完成 `COMPLETED` | 鑑賞期結束 |

表中沒有的轉換一律拒絕並留下紀錄。

### 交易一致性規則

* **防超賣**：以 PostgreSQL 條件式原子更新扣庫存，多商品依 `sku_id` 排序後在同一交易處理，任一項不足即整筆回滾。
* **訂單是唯一仲裁點**：付款、逾時、取消先以狀態 CAS 更新訂單，並在同一交易寫出庫存指令（Commit／Release／CancelRestock）到 Outbox。
* **庫存預留只能單向收斂**：`CANCELLED_RESTOCKED` 是終態；Commit 與 CancelRestock 不論到達順序，最終庫存都相同。唯一的例外是**重新保留**（ReReserveAndCommit）：
  * `RELEASED`：以條件式原子更新重新扣庫存，成功就轉 `COMMITTED`，不足則回報缺貨、狀態不變。
  * `HELD`（釋放指令還沒送達）：直接轉 `COMMITTED`；之後才到的 Release 不再生效。
  * `COMMITTED`：視為已完成，直接回報成功，不重複扣庫存。
  * `CANCELLED_RESTOCKED`：拒絕。
* **已釋放後才收到 Commit，或 Commit 找不到預留**：拒絕，不自動扣回庫存；要恢復只能走重新保留。重送也不會改變結果，所以事件算處理完成，不轉 `FAILED`；同時寫 `ERROR` 日誌、遞增 `mercato_inventory_command_rejected_total` 並告警，因為這代表訂單與庫存不一致。
* **Release 或 CancelRestock 比預留早到**：留下空紀錄，之後同一筆結帳的預留一律拒絕；空紀錄不可重新保留。
* **預留與建立訂單分開交易**：先預留庫存，再建立訂單。建單失敗就釋放庫存，漏掉的由孤兒預留清理處理。呼叫預留時，外層不可已有訂單交易。
* **付款期限**：建單時寫入 `payment_deadline_at = created_at + 15 分鐘`，之後不變更。
* **金流結果不明**：期限內維持待付款並主動查詢，單次逾時不可判定失敗或釋放庫存。到期仍不明則照常轉已逾時並釋放庫存，但繼續查詢；之後確認成功就依「付款成功的處理」判斷。
* **付款明確失敗（例如刷卡被拒）**：維持待付款並保留庫存，買家可在原付款期限內換卡重試。重試不延長期限；超過期限的新付款請求直接拒絕，不向金流商扣款。
* **付款成功的處理**：以**我方第一次確認付款成功的時間** `first_confirmed_at`（寫入後不變更）對照 `payment_deadline_at`。不使用金流商時間，也不使用重試當下的時間。
  * 期限後 30 分鐘內（含期限內）、訂單仍是待付款：用原本的預留直接轉已付款。
  * 期限後 30 分鐘內（含期限內）、訂單已逾時：重新保留庫存，成功就轉已付款；已被買走則維持已逾時並自動退款。**期限內付款但逾時排程先處理完，也適用這條。**
  * 超過 30 分鐘：一律退款，不轉已付款；仍是待付款則同時轉已逾時並釋放庫存。
  * 買家已取消的訂單：不論時間，一律退款。
* **一次結帳只有一筆有效付款**：由 `settled_payment_id` 鎖定第一筆讓訂單轉已付款的付款，其他成功付款自動退款。因過晚、缺貨或已取消而退款的付款不占用它。同一筆付款只裁決一次，重複通知不改變結果。
* **孤兒預留清理**（第 9 項）：由 `inventory` 掃描，透過 `inventory.api` 定義、`ordering` 實作的介面查訂單，`inventory` 不反向依賴 `ordering`。只處理仍為 `HELD` 的預留，釋放前必須先查訂單狀態。已付款則補送 Commit；取消中或已取消則執行冪等的 CancelRestock；查詢失敗則跳過。
* **退款**：有獨立狀態。首次呼叫後最多自動重試 5 次（可設定），仍失敗則轉人工處理 `MANUAL_REVIEW` 並告警。每次重試前先向金流商查詢，已退款就不再送出。訂單維持取消中，直到退款完成。

### API 錯誤語意

錯誤一律使用 RFC 9457 `application/problem+json`，並附上 `code` 與 `correlationId`。外部傳入的 `correlationId` 不合格式時，改用自動產生的值。

| 情況 | 回應 |
| ----- | ----- |
| 輸入錯誤、缺少必要標頭 | `400 INVALID_REQUEST` |
| 沒登入或 token 無效 | `401 UNAUTHENTICATED` |
| 權限不足 | `403 FORBIDDEN` |
| 帳號非 `ACTIVE`（停權、停用或已註銷，不透露具體狀態） | `403 ACCOUNT_NOT_ACTIVE` |
| 改自己的角色，或改自己持有角色的權限 | `403 SELF_ROLE_CHANGE_FORBIDDEN` |
| 資源不存在，或屬於別人 | `404 NOT_FOUND` |
| 重送的事件不是 `FAILED` | `409 EVENT_NOT_FAILED` |
| 停用或降權將使 `ACTIVE` 的 `SUPER_ADMIN` 歸零 | `409 LAST_SUPER_ADMIN` |
| 不在狀態圖上的轉換，或目標的類型或狀態不適用這個操作（含對買家用 `disable`、對員工用 `suspend`、異動已封存的商品） | `409 INVALID_STATUS_TRANSITION` |
| 內部開帳的 Email 已存在 | `409 ACCOUNT_ALREADY_EXISTS` |
| 角色代碼重複 | `409 ROLE_CODE_EXISTS` |
| 修改系統角色（`SUPER_ADMIN`、`BUYER`）的權限 | `409 SYSTEM_ROLE_IMMUTABLE` |
| 樂觀鎖 `expectedVersion` 不是最新 | `409 VERSION_CONFLICT` |
| 建立角色或修改角色權限時包含 `SUPER_ADMIN` 保留權限 | `409 RESERVED_PERMISSION` |
| P1 買家仍有未完成訂單／未結案退換貨鑑賞期，不能註銷 | `409 UNFINISHED_ORDERS` |
| 商品掛到有子分類的分類 | `409 CATEGORY_NOT_LEAF` |
| 刪除有子分類的分類 | `409 CATEGORY_HAS_CHILDREN` |
| 在有商品的分類新增子分類，或刪除有商品的分類 | `409 CATEGORY_HAS_PRODUCTS` |
| 同一層已有同名分類 | `409 CATEGORY_NAME_EXISTS` |
| 規格的屬性名稱與同商品其他規格不一致 | `409 SKU_SPEC_NAMES_MISMATCH` |
| 同商品已有相同的規格組合 | `409 SKU_SPEC_DUPLICATE` |
| 同一賣家已有相同的貨號 | `409 SKU_CODE_EXISTS` |
| 商品上架時沒有可售的規格 | `409 NO_ACTIVE_SKU` |
| 商品上架時沒有主圖，或移除上架中商品的主圖 | `409 PRIMARY_IMAGE_REQUIRED` |
| 停售上架中商品的最後一個可售規格 | `409 LAST_ACTIVE_SKU` |
| 購物車加入後超過種類或件數上限，或把已超過上限的數量再調高 | `409 CART_LIMIT_EXCEEDED`，`details.limitType` 分辨是種類（`DISTINCT_SKUS`）或件數（`QTY_PER_SKU`） |
| 被限流 | `429 RATE_LIMITED`（請稍後再試） |
| 商品無法購買（下架、草稿或不存在） | `409 ITEM_UNAVAILABLE`，列出全部無法購買的商品 |
| 價格已變 | `409 PRICE_CHANGED`，列出全部變價商品與最新價格 |
| 同一個 `Idempotency-Key` 搭配不同內容：結帳時品項、數量、預期價格或收件資訊不同；人工調帳時重用已成功的鍵，但 `skuId`、`delta` 或去除前後空白的 `reason` 不同；發起付款時付款方式不同 | `409 IDEMPOTENCY_KEY_CONFLICT` |
| 人工調帳扣減後可售量會小於 0 | `409 INSUFFICIENT_STOCK`，`details.availableQty` 為拒絕當下的可售量，不含本次扣減 |
| 人工調帳後可售量與預留量合計會超過 10,000,000 | `409 STOCK_LIMIT_EXCEEDED`，`details.totalQty` 為拒絕當下的總量，不含本次增量，`details.limit` 為 10,000,000 |
| 結帳時庫存不足 | `409 OUT_OF_STOCK`，列出這次結帳的全部缺貨商品 |
| 結帳時同一個 `Idempotency-Key` 還在處理中 | `409 CHECKOUT_IN_PROGRESS`，稍後用同一個 key 重試 |
| 發起付款時已超過付款期限 | `409 PAYMENT_DEADLINE_PASSED` |
| 發起付款時結帳已付款 | `409 CHECKOUT_ALREADY_PAID` |
| 發起付款時訂單已取消或取消中 | `409 CHECKOUT_CANCELLED` |
| 人工線下結案時，金流商已退款、處理中，或剛送出不到 10 分鐘 | `409 REFUND_HANDLED_BY_PROVIDER`，`details.providerStatus` 說明是哪一種 |
| 同一天的對帳正在執行 | `409 RECONCILIATION_IN_PROGRESS` |
| 金流商通知的主體超過 64 KB | `413 PAYLOAD_TOO_LARGE` |
| 未預期的錯誤 | `500 INTERNAL_ERROR`，不透露內部細節 |
| 沒有金鑰可驗證 token、授權查詢的資料庫故障，或開帳時 Keycloak 無法使用。搜尋時查詢庫存失敗，或購物車查詢商品、庫存失敗，整個請求回 `503 SERVICE_UNAVAILABLE`，不可當成缺貨或下架；購物車這時一定沒有寫入。金流未啟用，或同時付款的請求已達上限，這時一定沒有新增付款 | `503 SERVICE_UNAVAILABLE` |

結帳 API 必須帶 `Idempotency-Key`，以及每項商品的 `expectedPriceMinor`。發起付款也必須帶 `Idempotency-Key`；刷卡被拒不是 HTTP 錯誤，已有結果回 `200`、結果未明回 `202`，看回應的 `status`（見[付款設計 11.2](design/payment.md#112-發起付款)）。

## 七、標準 `Outbox` 事件信封規格（跨語言統一契約）

參考 CloudEvents 1.0 核心概念設計，不綁定 Java 型別，並將 `eventId`、`eventType`、`schemaVersion`、`traceparent` 同步抄寫至 Kafka Message Headers。

```
{
  "specversion": "1.0",
  "eventId": "019403f0-8a1c-7b2e-9c44-1f3a6b7c8d90",
  "eventType": "mercato.order.created",
  "schemaVersion": 1,
  "source": "mercato/ordering",
  "occurredAt": "2026-12-26T13:45:12.345Z",
  "aggregateType": "order",
  "aggregateId": "ord_019403f08a1b70008123",
  "aggregateVersion": 1,
  "partitionKey": "chk_019403f08a1b70007001",
  "checkoutId": "chk_019403f08a1b70007001",
  "sellerId": "sel_self_operated",
  "idempotencyKey": "ord_019403f08a1b70008123:v1:created",
  "correlationId": "req_9f2a4c1d8b3e4a70",
  "causationId": "cmd_checkout_77c12a",
  "traceparent": "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
  "datacontenttype": "application/json",
  "data": {
    "orderId": "ord_019403f08a1b70008123",
    "orderNo": "ORD-20261226-7K3M9Q",
    "customerId": "3f6c1b9e-5d0a-4c7e-9b32-8a1f0e6d2c47",
    "currency": "TWD",
    "totalAmountMinor": 128000,
    "items": [
      {
        "skuId": "sku_00981",
        "quantity": 2,
        "unitPriceMinor": 64000
      }
    ],
    "expiresAt": "2026-12-26T14:00:12.345Z"
  }
}

```

### 關鍵欄位約定

* **`eventId`**：使用 **UUIDv7**（按時間排序，利於 B-tree 索引與冪等去重）。

* **排序／分區鍵**：訂單與付款事件統一使用 `checkoutId`，確保同一個 Topic 內、同一次結帳的事件有序（跨 Topic 不保證，見第八節）；其他事件使用各自的 `aggregateId`。搭配 `aggregateVersion` 防止舊事件覆蓋新狀態。

* **金額欄位**：統一用整數最小貨幣單位 `*AmountMinor` ＋ `currency`，避免 JS/Python 浮點誤差。台幣依 ISO 4217 以「分」為單位：1 元＝`100`，P0 的金額必須是 `100` 的倍數。

* **`customerId`**：下單買家的登入身分，也就是 Token 的 `sub`（等於 `iam` 的 `account_id`）。不另設顧客編號；購物車以它找到要扣減的購物車。

* **時間欄位**：一律 UTC ISO-8601（尾綴 `Z`）。訂單事件的 `expiresAt` 就是 `payment_deadline_at`。

* **`traceparent`**：W3C Trace Context 標準格式，確保跨語言（Java → Kafka → Node.js / Go / Python）追蹤不斷裂。

### Topic 命名與下游掛接總表（P2 導入 Kafka 後生效）

> P0 由 Outbox Relay 在單體內投遞，沿用相同的事件名稱與信封。

| Kafka Topic | Partition Key | 發布者 | 消費者（跨階段） | 
| ----- | ----- | ----- | ----- | 
| `mercato.catalog.events.v1` | `productId`（分類事件用分類 ID） | `catalog` | `search`、P1 `storefront`（快取失效） |
| `mercato.order.events.v1` | `checkoutId` | `ordering` | `cart`、**P3 以後：`mercato-notifier-go`、`mercato-chat`、`mercato-risk-py`** | 
| `mercato.inventory.commands.v1` | `checkoutId` | `ordering` | `inventory` | 
| `mercato.payment.commands.v1` | `checkoutId` | `ordering` | `payment` | 
| `mercato.payment.events.v1` | `checkoutId` | `payment` | `ordering`、**P3 以後：`mercato-notifier-go`** | 
| `mercato.behavior.events.v1` | `sessionId` / `customerId` | P1 `storefront` 收集端 | **P3 以後：推薦系統（Python）**、分析管線 | 
| `mercato.<domain>.events.v1.dlq.<consumer>` | 原 Key | 各消費者 | 人工檢視、告警與批次重放 | 

### 庫存指令

| 事件類型 | 時機 |
| ----- | ----- |
| `mercato.inventory.commit_reservation` | 訂單由待付款轉已付款 |
| `mercato.inventory.release_reservation` | 未付款的訂單逾時或取消 |
| `mercato.inventory.cancel_restock` | 已付款的訂單進入取消中 |

* `data` 只有 `checkoutId`。由訂單狀態轉換在同一交易寫出（第 7 項起）。
* 使用獨立的 topic，購物車等其他消費者失敗時，不會擋住庫存指令。
* 消費者對自己 topic 內不認得的類型、版本或格式，以不可重試的錯誤直接轉 `FAILED`，修正後可重送。訂閱事件 topic 的消費者遇到與自己無關的類型則略過。

### 訂單事件與退款指令

* P0 的訂單事件只有 `mercato.order.created`，每張訂單一筆，與建單同一交易寫出。其他狀態事件等有消費者再加。
* 需要退款時，`ordering` 以 `mercato.payment.request_refund` 通知 `payment`，走獨立的 `mercato.payment.commands.v1`，購物車扣減失敗時不會擋住退款。欄位見[訂單設計 7.3](design/ordering.md#73-退款指令)。
* `payment` 發出兩種事件：`mercato.payment.succeeded` 與 `mercato.payment.refund_completed`，各與狀態變更同一交易，走 `mercato.payment.events.v1`。付款失敗 P0 不發事件。欄位見[訂單設計 7.4](design/ordering.md#74-付款事件已確認)。

## 八、PostgreSQL `outbox_events` 與 `processed_events` DDL

P0 採用 **Polling Relay**（搭配 `FOR UPDATE SKIP LOCKED` 支援多實例併發安全），未來可演進至 Debezium CDC 讀 WAL。

* `SKIP LOCKED` 本身不保證順序。Relay 查詢需加上 `NOT EXISTS` 條件：同一個 `topic`、同一個 `partition_key` 還有更早的未發布事件時，不得先送出較新的事件。
* **先後只看 `sequence_id`**，不看 `occurred_at`，因此不受各實例時鐘誤差影響。`OutboxWriter` 寫入前，先對 `(topic, partition_key)` 取交易級諮詢鎖，讓 `sequence_id` 的順序等於交易提交的順序。
* 同一筆交易要寫入多個 `partition_key` 時，一律依固定順序寫入，避免死鎖。
* 訂單與付款事件的 `partition_key` 使用 `checkoutId`，其他事件使用各自的 `aggregateId`。
* **資料表位置**：P0 單體共用一個基礎設施 Schema `mercato_outbox`，由 `libs/outbox-core` 擁有；各模組只能透過 `OutboxWriter` 與 `InboxGuard` 存取，不可直接讀寫。P2 拆出的服務各自擁有一份。
* **順序保證的範圍**：只保證**同一個 `topic`、同一個 `partition_key`** 的事件有序，與 P2 的 Kafka 一致。不同 `topic`（例如訂單與付款事件）不保證順序，也不會互相阻塞。跨模組的正確性一律由訂單狀態 CAS、冪等處理和庫存單向收斂保證，不可依賴到達順序。
* **投遞失敗**：首次投遞加 5 次自動重試（可設定）仍失敗，事件轉為 `FAILED`，並遞增 `mercato_outbox_failed_total`、寫入 `ERROR` 日誌觸發告警。同一個 `topic`、同一個 `partition_key` 的後續事件繼續等待，以維持順序；其他事件不受影響。
* **沒有訂閱者**：視為投遞失敗，照常重試並告警，不可標為已發布。應用程式啟動完成後才開始輪詢。
* **告警的定義（P0a）**：該筆 `ERROR` 日誌在 Loki 查得到，且 Grafana 有依指標或 `FAILED` 筆數觸發的規則。需要告警的有三種，各有一條規則：事件轉 `FAILED`、庫存指令被拒絕（`mercato_inventory_command_rejected_total`）、審計寫入失敗（`mercato_audit_write_failed_total`）。
* **不可重試的錯誤**：消費者明確回報重試也不會成功時（例如內容不合規格），直接轉 `FAILED` 並告警，不再重試。
* **人工重送**：只能把 `FAILED` 重設為 `PENDING`，並將 `retry_count` 歸零；重複投遞由 Inbox 去重。重送功能屬於 P0a 第 2 項；對外的 `POST /api/v1/admin/outbox/{eventId}/replay` 需要員工權限與審計紀錄，因此在第 4 項完成後才開放。

```
-- 1. 發布端：交易型發件匣（Outbox Table）
CREATE TABLE mercato_outbox.outbox_events (
    sequence_id       BIGINT       GENERATED ALWAYS AS IDENTITY NOT NULL UNIQUE, -- 唯一的排序依據
    event_id          UUID         PRIMARY KEY,              -- UUIDv7
    aggregate_type    VARCHAR(64)  NOT NULL,
    aggregate_id      VARCHAR(64)  NOT NULL,
    partition_key     VARCHAR(64)  NOT NULL,                 -- 排序／分區鍵；訂單與付款事件為 checkoutId
    aggregate_version BIGINT       NOT NULL,
    event_type        VARCHAR(128) NOT NULL,
    schema_version    INTEGER      NOT NULL DEFAULT 1,
    topic             VARCHAR(128) NOT NULL,
    idempotency_key   VARCHAR(192) NOT NULL,
    correlation_id    VARCHAR(128) NOT NULL,
    causation_id      VARCHAR(128),
    traceparent       VARCHAR(128),
    payload           JSONB        NOT NULL,
    status            VARCHAR(20)  NOT NULL DEFAULT 'PENDING', -- PENDING | PUBLISHED | FAILED
    retry_count       INTEGER      NOT NULL DEFAULT 0,
    next_retry_at     TIMESTAMPTZ  NOT NULL,                 -- 時間欄位都由應用層的 Clock 傳入
    last_error        TEXT,
    occurred_at       TIMESTAMPTZ  NOT NULL,
    published_at      TIMESTAMPTZ,
    created_at        TIMESTAMPTZ  NOT NULL,

    CONSTRAINT uq_outbox_idempotency UNIQUE (idempotency_key),
    CONSTRAINT chk_outbox_status CHECK (status IN ('PENDING', 'PUBLISHED', 'FAILED'))
);

CREATE INDEX idx_outbox_pending_poll
    ON mercato_outbox.outbox_events (next_retry_at, sequence_id)
    WHERE status = 'PENDING';

CREATE INDEX idx_outbox_pending_sequence
    ON mercato_outbox.outbox_events (sequence_id)
    WHERE status = 'PENDING';

CREATE INDEX idx_outbox_partition_active
    ON mercato_outbox.outbox_events (topic, partition_key, sequence_id)
    WHERE status IN ('PENDING', 'FAILED');

-- 2. 消費端：冪等去重表（Inbox Pattern）
CREATE TABLE mercato_outbox.processed_events (
    consumer_group VARCHAR(128) NOT NULL,
    event_id       UUID         NOT NULL,
    event_type     VARCHAR(128) NOT NULL,
    processed_at   TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (consumer_group, event_id)
);

```

## 九、已拍板決策（2026-12-27）

| 項目 | 決策 |
| ----- | ----- |
| **商業模式** | 多賣家平台，第一版以單一自營賣家上線 |
| **技術棧** | Java 25 LTS＋Spring Boot 4.2 |
| **部署形態** | 模組化單體起步，P2 依壓測數據拆分 |
| **IaC** | 預設 Terraform，P2 導入 |
| **多幣別** | P0 只支援台幣，保留 `currency` 欄位；金額用整數最小單位 |
| **身份驗證** | Keycloak，買家與員工分開管理，不自建登入系統 |
| **搜尋引擎** | P0a 用 PostgreSQL，P0b 導入 OpenSearch 並比較數據 |
| **風控模式** | 延到 P3 以後再決定 |

## 十、驗收標準

> 詳細測試方法見 [P0a 測試計畫](p0a-test-plan.md)。

### 失敗情境

| # | 情境 | 預期結果 |
| ----- | ----- | ----- |
| 1 | 多人搶最後一件 | 只有一人成功，其他人看到缺貨 |
| 2 | 買家連點或網路重送結帳 | 只產生一筆訂單，回傳相同結果 |
| 3 | 結帳時價格或庫存已變 | 不建立訂單，請買家重新確認 |
| 4 | 多項商品中有一項缺貨 | 整筆不成立，不留下部分預留，並告知全部缺貨商品 |
| 5 | 金流逾時，結果不明 | 期限內維持待付款並主動查詢；到期仍不明則轉已逾時並繼續查詢 |
| 6 | 付款通知重複或亂序 | 只生效一次，狀態不倒退 |
| 7 | 逾時或取消後才付款成功 | 逾時：寬限期內重新保留庫存，失敗或超過則退款；買家已取消：一律退款 |
| 8 | 付款成功與逾時釋放同時發生 | 結果只有一種，不會已付款卻沒庫存 |
| 9 | 付款已記錄，後續處理中斷 | 重啟後自動接續，不掉單 |
| 10 | 取消與出貨同時發生 | 只有一方成功 |
| 11 | 退款失敗 | 停在取消中；首次呼叫加 5 次自動重試仍失敗，則轉人工並告警 |
| 12 | 我方與金流商紀錄不一致 | 對帳找出差異並告警 |
| 13 | 同一次結帳付款兩次 | 只保留一筆有效付款，其他自動退款 |
| A | 付款後立刻取消，指令亂序到達 | 庫存仍正確 |
| B | 背景程序停擺超過 45 分鐘 | 已付款訂單的預留庫存不會被誤放 |
| C | 恢復晚到付款途中當機，重啟時已過寬限期 | 不會退了款卻仍扣著庫存 |

### 效能目標（P0b，壓測後校準）

* **搜尋**：100 萬筆商品規格下，p95 低於 300 ms。
* **結帳**：每秒 200 筆、80/20 流量分佈，p95 低於 800 ms（不含金流商時間），報告需註明硬體規格。
* **單一熱點**：1,000 人搶一件不超賣、不崩潰、不拖垮其他商品下單，不綁定 800 ms。

## 十一、P0a 開發項目

| 批次 | # | 項目 | 主要驗收標準 | 情境 |
| ----- | ----- | ----- | ----- | ----- |
| 一 | 1 | 專案骨架與 CI | 一個指令啟動本機環境；跨模組違規時 CI 會失敗 | – |
| 一 | 2 | 可靠事件（Outbox／Inbox） | 任意時點中斷不遺失、重送只生效一次、同一筆結帳保持順序；投遞失敗會告警並可重送 | 9 的基礎 |
| 一 | 3 | 庫存 | 不超賣；多商品全有或全無；指令亂序或重複仍正確 | 1、4 |
| 二 | 4 | 登入與權限 | 買家不能使用後台 API；後台寫入都有審計紀錄；開放事件重送 API | – |
| 二 | 5 | 商品與基本搜尋 | 支援多規格；可依關鍵字、分類、價格查詢 | – |
| 二 | 6 | 購物車 | 價格或庫存有變動時會告知買家 | – |
| 二 | 7 | 結帳與訂單狀態 | 重送只產生一筆訂單；不合法轉換一律拒絕；缺貨時列出全部缺貨商品 | 2、3 |
| 三 | 8 | 付款與假金流 | 可模擬逾時、重複、亂序；多付自動退款 | 5、6、13 |
| 三 | 9 | 逾時與晚到付款 | 競態結果只有一種；當機重啟後仍正確 | 7、8、9、B、C |
| 四 | 10 | 取消與退款 | 取消與出貨只有一方成功；退款多次失敗轉人工 | 10、11、A |
| 四 | 11 | 後台 API 與出貨 | 可管理商品、庫存、出貨，走完到「已完成」 | – |
| 四 | 12 | 對帳 | 能找出我方與金流商的差異並告警 | 12 |

### 第一批收尾（第二批最先完成）

* 資料庫統計資訊過期、`FAILED` 事件與被擋住的事件各 5,000 筆時，單次認領 p95 低於 100 毫秒，報告註明硬體（[驗收報告](qa/p0a-batch1-acceptance.md) B1）。CI 只檢查資料量增加時不會不成比例變慢。
* 消費者執行期間，寫入同一個 `topic`、同一個 `partition_key` 的事件不會卡死，也不會被擋住。
* 庫存指令接上 Outbox 與 Inbox：重複、亂序或處理中斷，最終庫存都正確。
* 不可重試的錯誤直接轉 `FAILED`；告警符合第八節的定義。

### 第二批驗收標準

**第 4 項：登入與權限**

* 買家與員工使用 Keycloak 的兩個獨立 realm。沒登入或 token 無效回 `401`；用另一個 realm 的有效 token 或角色不足回 `403`。
* 不需登入的路徑只有 `/api/v1/products/**`、`/api/v1/search/**`、`/api/v1/inventory/availability` 與 `/actuator/health/**` 的 `GET`、`HEAD`，以及模組六上線後的 `POST /api/v1/webhooks/payments/{provider}`（不用 Token，改驗金流商簽章）；API 文件只在本機公開。未設定規則的路徑預設拒絕。
* 要檢查 token 的簽發者與 `audience`。Access token 有效 270 秒，容許 30 秒的時鐘誤差（合計最長 5 分鐘）。停用帳號或收回角色改為**即時生效**（透過每次受保護 API 請求查核 `mercato_iam` 狀態與權限；註：此行為於 `docs/design/iam.md` 第八節**過渡步驟 4** 將授權來源切換為 `database` 後正式生效，過渡期前仍最慢於 Access Token 到期時生效）。沒有金鑰可驗證時回 `503`，不可放行。
* 買家只能存取自己的資料；存取別人的資源回 `404`，不透露是否存在。本項先用測試用路徑驗證，第 7 項再用訂單查詢 API 驗證。
* 員工角色演進為 `SUPER_ADMIN`（原 `ADMIN`；最高管理與 IAM 權限，含 5 項保留權限（模組六再加入 `payment:refund:manual_settle`）、檢視審計日誌與重送事件）與 `OPS_ADMIN`（原 `OPERATOR`；日常營運，不可重送事件、不可檢視審計日誌）。後端授權一律採**資料驅動權限點（Permission）檢查**，不在業務邏輯中寫死角色名稱；`OPS_ADMIN` 的其他營運權限在第 11 項驗收。
* 後台寫入成功就一定有審計紀錄，寫入回滾則不留「成功」紀錄。內容包含操作者、時間、動作、對象、異動前後與 `correlationId`。
* 已登入者被拒絕的後台操作（`403`、`404`、`409`）用獨立交易寫審計；`401` 只寫日誌與指標。審計寫入失敗時仍維持拒絕並告警。
* 審計紀錄只能新增，以資料庫 trigger 擋下 `UPDATE`、`DELETE`、`TRUNCATE`；不防範資料庫管理者。
* `GET /api/v1/admin/outbox/events?status=FAILED`：查詢失敗的事件，兩種角色都可用。由新到舊排序，分頁規則同第 5 項；不回傳 `payload`。本批 `status` 只接受 `FAILED`，其他值回 `400`。
* `POST /api/v1/admin/outbox/{eventId}/replay`：限 `ADMIN`。只接受 `FAILED`，其他狀態回 `409 EVENT_NOT_FAILED`，不存在回 `404`。

**第 5 項：商品與基本搜尋**

* 一個商品屬於一個賣家（`seller_id`，建立後不可改），可有多個規格（SKU）；規格帶相同賣家的副本、規格屬性、必填的貨號、價格與 `price_version`。價格至少 1 元，真的改變時 `price_version` 才加一。
* 商品狀態：草稿 → 上架，上架與下架可互轉，三者都可轉為終態「已封存」；封存後只能改分類。上架時至少要有一個上架的規格與一張主圖；單一規格也可下架，但不可下架上架中商品的最後一個規格。買家只看得到上架的商品與規格；沒有上架規格的既有商品視同下架。規格異動也讓商品的 `aggregateVersion` 加一。
* 下架後，商品詳情與結帳立即生效；搜尋允許延遲，正常情況 5 秒內。
* 搜尋以商品為單位，可組合關鍵字、分類（含子分類）、品牌與價格區間；結果標示是否有貨，查詢當下向 `inventory` 取得。任一上架規格的價格落在區間（含上下限）即符合。
* 關鍵字比對商品名稱、品牌、分類名稱（含上層）與規格值；以空白分詞、全部符合、不分大小寫、不轉換繁簡。標點與符號一律視為空白，沒有萬用字元，例如「100%」等同「100」；只有符號時回傳空結果。單字與兩個字的詞（例如「耳機」）也要找得到。
* 排序支援相關度（有關鍵字時預設）、最新上架（沒有關鍵字時預設）、價格由低到高、由高到低。價格排序用上架規格的最低價，同值以商品 ID 排序。相關度依序為名稱完全相同、名稱包含全部詞、名稱與品牌及分類合起來符合、需要規格值才符合，同級時最新上架的在前。最新上架以商品最近一次上架的時間為準，只重新上架規格不更新。
* 使用游標分頁，參數為 `size`（全部 API 統一），每頁預設 20 筆、最多 100 筆，超過回 `400`。資料沒有變動時，翻頁不重複、不遺漏。
* `search` 有自己的索引資料，由商品與分類事件更新，不可直接查 `catalog` 的資料表。事件重複或亂序時，不可用舊資料覆蓋新資料。
* 索引可由內部指令全部重建：透過 `catalog` 公開 API 分批讀取，重建期間仍可查詢，完成後與 `catalog` 一致。
* `GET /api/v1/products/categories` 提供分類清單，`GET /api/v1/inventory/availability` 提供規格是否有貨（不回數量），都不需登入。
* 本項提供模組 API、買家查詢 API 與範例資料；後台的商品管理 API 屬第 11 項。

**第 6 項：購物車**

* 需要登入；一位買家一個購物車。訪客購物車延到 P1。
* API：`GET /api/v1/cart` 查看、`POST /api/v1/cart/items` 加入、`PUT /api/v1/cart/items/{skuId}` 改數量、`DELETE /api/v1/cart/items/{skuId}` 移除、`DELETE /api/v1/cart` 清空。兩個 `DELETE` 都回 `204`，不查商品與庫存；其餘回完整購物車。
* 可加入、改數量、移除。「加入」逐次累加，重送也會累加；「改數量」以最後一次為準。併發操作不遺失更新。
* 預設每種規格 1 至 99 件、最多 50 種規格，可設定。單次輸入的數量為 0 或超過上限回 `400 INVALID_REQUEST`；累加後超過件數或種類上限回 `409 CART_LIMIT_EXCEEDED`。兩者都不改變購物車。
* 調低上限後，舊購物車保留，兩種上限各管各的：種類已達或超過上限時，只是不能加入新的規格；某規格的件數已達或超過上限時，只是該規格不能再增加。改數量時，調低或維持原數量一律可以，即使仍超過新上限；已超過上限還要調高，回 `409 CART_LIMIT_EXCEEDED`。
* 無法購買的商品不可加入；缺貨商品可加入並標示。
* 查看購物車時顯示目前價格，並標示變價、缺貨、庫存不足、已下架的商品；只給警示，不顯示庫存數量。變價以最近一次加入時的價格為準，改數量與查看都不更新。不自動移除商品，也不自動改數量。
* 購物車不鎖定價格，也不預留庫存。

**第 7 項：結帳與訂單狀態**

流程與價格：

* 流程：檢查冪等鍵 → 檢查商品是否可購買 → 檢查價格 → 預留庫存 → 建立訂單。預留與建單分開交易。
* 結帳商品以請求為準，可只結購物車的一部分；數量與種類上限和購物車相同。
* 依可購買、價格、庫存的順序檢查，一次只回一種錯誤，並列出該種錯誤的全部商品。三者都不建立訂單、不留下預留。
* 缺貨清單以同一次預留嘗試中逐項檢查的結果為準，至少一項，只反映當下。庫存介面需改為回傳全部缺貨商品。
* 訂單使用檢查通過時的價格，之後改價或下架不影響這次結帳。訂單保存當時的商品名稱、規格、單價與數量。

冪等：

* `Idempotency-Key` 以買家為範圍。內容依 SKU 排序後，比對商品、數量、`expectedPriceMinor` 與收件資訊。
* 請求通過輸入檢查與限流後，key 就綁定內容；不論上次結果為何，換內容一律回 `409 IDEMPOTENCY_KEY_CONFLICT`。P0a 不刪除 key。
* 只固定保存建單成功，以及 `ITEM_UNAVAILABLE`、`PRICE_CHANGED`、`OUT_OF_STOCK` 三種結果；買家重新確認後要換新的 key。其他錯誤可用同一個 key 重試。
* 同一個 key 正在處理時，重複的請求最多等 5 秒，仍未完成回 `409 CHECKOUT_IN_PROGRESS`。
* 處理中當機，30 秒後可由重送的請求接手：已通過檢查且未滿 2 分鐘，就沿用原 `checkoutId`、保存的價格與付款期限繼續；還沒通過檢查則重新檢查；滿 2 分鐘則釋放預留，換新的 `checkoutId` 重新檢查，避免買家拿到快到期的訂單。
* 建單失敗並釋放庫存後，同一個 key 重試要換新的 `checkoutId`。
* 已知限制：預留後當機且買家不再重送時，庫存會被占住，直到第 9 項的孤兒預留清理完成。

訂單與其他：

* 訂單狀態只能依第六節的表轉換，以 CAS 更新。建單與每次成功轉換都寫入狀態歷程。
* 不合法的轉換一律拒絕，並用獨立交易留下紀錄。要求轉到目前的狀態視為重複，不算違規；CAS 搶輸時重新讀取狀態，再依表判斷，並重新檢查該轉換的全部條件。例如付款搶輸給逾時後，必須先重新保留庫存成功，才能由已逾時轉已付款，不可直接再轉一次。
* 狀態轉換在同一交易寫出對應的庫存指令。
* 結帳 API 為 `POST /api/v1/checkouts`；買家用 `GET /api/v1/orders` 與 `GET /api/v1/orders/{orderId}` 查詢自己的訂單；清單由新到舊排序，分頁規則同第 5 項。
* 建單成功後，由訂單事件從購物車扣除已結帳的數量，最多扣到 0，只扣一次；結帳期間多加的數量要保留。扣除只看數量，不分辨是哪一次加入；扣除前買家移除後又重新加入同一商品時，仍會被扣。扣除失敗不影響訂單與庫存。
* 限流：每位買家每分鐘 10 次結帳，可設定、可關閉；同一個 key 只在第一次計次。Redis 逾時上限 100 毫秒，逾時或中斷時放行。
* 透過 API 補驗情境 1：關閉限流，1,000 人搶 1 件，恰好 1 筆成功、999 筆 `409 OUT_OF_STOCK`、沒有 5xx。
* Redis 售罄短快取本批不做，等 P0b 壓測後決定。
* 付款、逾時、取消的 API 與排程分別屬第 8、9、10 項；本項先完成狀態轉換規則。

## 十二、P0 必交 ADR

1. `ADR-0001`：命名規範、Schema-per-Module 與強制邊界
2. `ADR-0002`：模組化單體起步與拆分服務的條件
3. `ADR-0003`：防超賣選用 PostgreSQL 條件更新而非 Redis Lua
4. `ADR-0004`：Transactional Outbox 與 `EventPublisher` 抽象
5. `ADR-0005`：付款、逾時、取消的競態仲裁與庫存狀態機
6. `ADR-0006`：PostgreSQL 與 OpenSearch 百萬筆搜尋比較
7. `ADR-0007`：Mock PSP 故障注入與 Stripe 測試模式
8. `ADR-0008`：身分與授權邊界
9. `ADR-0009`：每次請求查資料庫的即時撤權與 Keycloak 最終同步
10. `ADR-0010`：登入類事件如何進入審計
11. `ADR-0011`：商品聚合邊界
