# 商品目錄與搜尋需求追蹤矩陣

本表逐條對應 [PRD／SRS §三、四及 §7.1](prd-srs.md) 與[驗收計畫](qa-test-plan.md)。原計畫基準 `17f1718`，10 條功能與 5 條非功能需求均已配置案例。

## 2027-01-02 商品後台前端驗收（`CAT-UI-A01`～`A07`）

- **後台前端 E2E 驗收（`f277374`，含 PR #92、#95、#101）**：[f277374 後台前端真實前後端 E2E 驗收紀錄](../qa/catalog-ui-f277374/README.md)（實測 37 項全數通過，含 Keycloak OIDC 實機登入、`AUTHORIZATION_SOURCE=database` 權限守衛、`CAT-UI-A01`～`A07` 正向與 5 項拒絕情境及 `mercato-web` 250 項前端測試與建置；其餘項目見[未實機測試的項目](../qa/catalog-ui-f277374/README.md#untested-items)）。

| 畫面／範圍 | 結果（f277374） | 實測涵蓋內容 |
|---|---|---|
| 後台權限守衛與導覽列 | 通過 | 5 組資料庫權限矩陣（`catalog:category:write`、`catalog:product:read`／`write`／`publish`）導覽列顯示／隱藏、按鈕控制與直連受保護 URL 整頁無權限守衛。 |
| `CAT-UI-A01` 商品清單 | 通過 | 狀態、父／子分類、完整貨號（不分大小寫）篩選與游標分頁「載入更多」。 |
| `CAT-UI-A02` 建立商品 | 通過 | 完整欄位建立草稿、整數元換算為分、未儲存離頁提示、建立後導向 `A03` 草稿提示。 |
| `CAT-UI-A03` 商品詳情與編輯 | 通過 | 草稿提示重整頁面與上架後皆不重複出現、`expectedVersion` `409` 衝突比較表與手動重送、未儲存離頁提示。 |
| `CAT-UI-A04`～`A06` SKU、改價與生命週期 | 通過 | 新增／編輯 SKU、改價與詳情表即時同步、上架／下架（必填原因）／封存（不可逆警語與終態按鈕限制）、SKU 停售與恢復可售即時同步。 |
| `CAT-UI-A07` 分類管理 | 通過 | 1～3 層分類樹建立與第 3 層限制、更名與選填原因、刪除空葉／含子分類阻擋／受商品引用 `409`、未儲存離頁提示、`409` 衝突與斷線恢復。 |
| `CAT-UI-B01`～`B02` 買家前台 | 未到階段 | 買家搜尋、商品詳情、HTML 快取／清除與前台庫存顯示待 P1 前台交付後驗收。 |

## 2026-12-31 後端驗收

- **最新重驗（`ed6e4da`，#81）**：[CAT-QA-23 事件追蹤與 Loki 重驗紀錄](../qa/catalog-ed6e4da/README.md)（含前輪 `47dd2fe` #79 事件追蹤四項與本輪 `ed6e4da` #81 Loki 匯出六項）。
- **初驗歷史（`632170d`，#78）**：[632170d 逐案結果、測試名稱與證據](../qa/catalog-632170d/README.md)｜[main CI](https://github.com/joe830507/mercato-platform/actions/runs/52943254487/job/163914623862)。

結果只計當期後端子條件；以下保留 `632170d` 歷史判定並並列 `ed6e4da` 重驗結果。

| 案例 | 初驗（632170d） | 重驗（ed6e4da） | 適用範圍與待驗項目 |
|---|---|---|---|
| CAT-QA-01～20 | 通過 | —（沿用 632170d；後台前端見 `f277374`） | FR-001～010、NFR-001、002、004 的當期 API、交易、資料與架構檢核；後台前端 `CAT-UI-A01`～`A07`（05 畫面換算、16 衝突 UI、20 後台頁面權限與清單篩選）已於 [f277374](../qa/catalog-ui-f277374/README.md) 通過。05 舊單及新結帳、08～10 買家前台圖片／庫存／篩選畫面、13 購物車與結帳、19 購物車與訂單仍屬未到階段。 |
| CAT-QA-21、22、24 | 未到階段 | 未到階段 | HTML 快取與清除、NFR-003 百萬 SKU 與 OpenSearch、後續媒體、審核、促銷和賣家功能。 |
| CAT-QA-23 | 失敗 | 通過 | FR-008 的重試、阻塞、授權重送及收斂與 NFR-005 指標告警（[632170d 紀錄](../qa/catalog-632170d/alerts.md)），加上下兩項重驗皆通過。Kafka 消費端接續追蹤未到階段。 |
| CAT-NFR-005 事件追蹤 | 失敗 | 通過（47dd2fe） | 632170d 原缺 Outbox traceparent 與 Relay 原事件關聯；47dd2fe（#79）重驗 HTTP 寫入 10/10 traceparent 與 Tempo、無請求脈絡、Relay stdout 與重送四項通過。Kafka 消費端接續追蹤未到階段。 |
| CAT-NFR-005 Loki | 失敗 | 通過（ed6e4da） | 632170d 原缺應用日誌匯出；ed6e4da（#81）重驗 Loki INFO/WARN/ERROR、Relay retry/FAILED 關聯、日誌 trace_id 查 Tempo、低基數索引標籤、合成密鑰與句尾信箱遮蔽零命中、停 LGTM 不阻塞且 stdout 繼續六項通過。已接受啟動早期僅 stdout、長停機佇列溢出不補送、無名稱或固定形狀密鑰無法辨識之限制。 |

## 需求對照

來源欄的「設計」指[系統分析與設計](../design/catalog-search.md)，「ADR」指[ADR-0011](../adr/ADR-0011-product-aggregate-boundary.md)，「API」指[OpenAPI](../api/catalog-search-openapi.yaml)，「DB」指[資料庫設計](db-schema.md)，「UI」指[前後台規格](ui-spec.md)，「平台」指[mercato.md](../mercato.md)。每列另以同編號的 PRD 條文為依據。

| 需求 | 驗收子條件 | 案例 | 補充來源 |
|---|---|---|---|
| CAT-FR-001 | SPU 共通欄位與固定賣家、單規格與多 SKU、貨號格式及賣家內唯一、100 SKU／5 屬性、含停售維度一致與組合唯一、單 SKU 可改維度、聚合共用版本與資料庫約束。 | [CAT-QA-01](qa-test-plan.md#cat-qa-01)、[CAT-QA-02](qa-test-plan.md#cat-qa-02)、[CAT-QA-07](qa-test-plan.md#cat-qa-07)、[CAT-QA-16](qa-test-plan.md#cat-qa-16)、[CAT-QA-17](qa-test-plan.md#cat-qa-17) | 設計 §2.2、4.1；ADR 決策 1–4；DB §3 |
| CAT-FR-002 | 草稿上架、上下架與三態封存、SKU 啟停、上架主圖及至少一可售、最後可售保護、封存後僅可改分類、所有商品與 SKU 無實體刪除；P2 審核／強制下架。 | [CAT-QA-03](qa-test-plan.md#cat-qa-03)、[CAT-QA-04](qa-test-plan.md#cat-qa-04)、[CAT-QA-08](qa-test-plan.md#cat-qa-08)、[CAT-QA-15](qa-test-plan.md#cat-qa-15)、[CAT-QA-24](qa-test-plan.md#cat-qa-24) | 設計 §2.1、4.3、6.3；ADR；API 商品寫入 |
| CAT-FR-003 | TWD 單一基礎價、整數元上下限、DB／API／事件用分、改價後新結帳及舊訂單快照、促銷階段邊界。 | [CAT-QA-05](qa-test-plan.md#cat-qa-05)、[CAT-QA-13](qa-test-plan.md#cat-qa-13)、[CAT-QA-24](qa-test-plan.md#cat-qa-24) | 設計 §2.2、4.2；平台第 5 項；UI 金額 |
| CAT-FR-004 | 營運維護 1～3 層／第 4 層拒絕、根層與同父名稱唯一、單一葉節點掛載、商品與子節點互斥、不可刪有子或任一狀態商品的分類、封存可移類；P1 多分類及標籤。 | [CAT-QA-04](qa-test-plan.md#cat-qa-04)、[CAT-QA-06](qa-test-plan.md#cat-qa-06)、[CAT-QA-07](qa-test-plan.md#cat-qa-07)、[CAT-QA-20](qa-test-plan.md#cat-qa-20)、[CAT-QA-24](qa-test-plan.md#cat-qa-24) | 設計 §4.4、6.4；DB 分類鎖；API 分類 |
| CAT-FR-005 | SPU 0～10 張、一主圖、架上移除防護、SKU 選配與回退；HTTPS URL 靜態邊界、禁止後端抓取、前後台 no-referrer 與破圖處理；P1 直傳驗真、P2 內容審核／掃毒。 | [CAT-QA-03](qa-test-plan.md#cat-qa-03)、[CAT-QA-08](qa-test-plan.md#cat-qa-08)、[CAT-QA-24](qa-test-plan.md#cat-qa-24) | 設計 §2.2–2.3；API 圖片；UI 圖片 |
| CAT-FR-006 | 僅架上商品／可售 SKU，缺貨仍可查、庫存另讀、可售 SKU 單價或最低～最高價；P0a 標題／品牌／分類含祖先／可售規格值，P0b 描述、中文分詞與容錯。 | [CAT-QA-09](qa-test-plan.md#cat-qa-09)、[CAT-QA-10](qa-test-plan.md#cat-qa-10)、[CAT-QA-11](qa-test-plan.md#cat-qa-11)、[CAT-QA-22](qa-test-plan.md#cat-qa-22)、[CAT-QA-24](qa-test-plan.md#cat-qa-24) | 設計 §5.1–5.4、6.2；API 買家查詢；UI 列表與詳情 |
| CAT-FR-007 | 可組合分類含後代、任一可售價含端點、負值／反向範圍；B1 點品牌完整比對及無品牌清單；四種排序、預設與同值決勝；size 1～100 預設 20、不透明游標綁定與無重漏；P1+ 銷量／評分。 | [CAT-QA-10](qa-test-plan.md#cat-qa-10)、[CAT-QA-12](qa-test-plan.md#cat-qa-12)、[CAT-QA-24](qa-test-plan.md#cat-qa-24) | 設計 §5.2、6.2、11 B1；API searchProducts；平台第 5 項 |
| CAT-FR-008 | 商品異動與 Outbox 同交易、正常 5 秒、Inbox 去重與版本防回退；分類墓碑與商品先到、可中斷並行重建；PDP／購物車／結帳回源、P0b 索引、P1 HTML 事件失效及 TTL。 | [CAT-QA-13](qa-test-plan.md#cat-qa-13)、[CAT-QA-14](qa-test-plan.md#cat-qa-14)、[CAT-QA-19](qa-test-plan.md#cat-qa-19)、[CAT-QA-21](qa-test-plan.md#cat-qa-21)、[CAT-QA-22](qa-test-plan.md#cat-qa-22)、[CAT-QA-23](qa-test-plan.md#cat-qa-23) | 設計 §5.5–5.6、7.2；ADR；平台前台渲染；UI Q-11／12 |
| CAT-FR-009 | 所有 SPU／SKU 更新必帶商品 expectedVersion、同商品跨 SKU 競爭、priceVersion 用途、409 現行版本與重讀；落敗無覆蓋、事件或成功審計。 | [CAT-QA-05](qa-test-plan.md#cat-qa-05)、[CAT-QA-15](qa-test-plan.md#cat-qa-15)、[CAT-QA-16](qa-test-plan.md#cat-qa-16)、[CAT-QA-18](qa-test-plan.md#cat-qa-18) | 設計 §4.1–4.3；ADR 決策 2；API 寫入與 UI 衝突提示 |
| CAT-FR-010 | SPU 上下架／封存、SKU 改價／啟停、換分類及分類樹增改刪；操作者、UTC、目標、前後值、原因、關聯 ID、原子性與拒絕紀錄；下架及封存原因 trim 後 5～500 Unicode 字元；P2 審核與強制下架。 | [CAT-QA-04](qa-test-plan.md#cat-qa-04)、[CAT-QA-16](qa-test-plan.md#cat-qa-16)、[CAT-QA-18](qa-test-plan.md#cat-qa-18)、[CAT-QA-24](qa-test-plan.md#cat-qa-24) | 設計 §6.3–6.4、8.1；API reason；UI 原因輸入 |
| CAT-NFR-001 | Schema 隔離及禁止跨 Schema JOIN／FK／View、公用模組 API 與事件、ArchUnit 和 Spring Modulith 的 CI 守門。 | [CAT-QA-13](qa-test-plan.md#cat-qa-13)、[CAT-QA-14](qa-test-plan.md#cat-qa-14)、[CAT-QA-19](qa-test-plan.md#cat-qa-19) | 設計 §一、7.1；DB §一；ADR |
| CAT-NFR-002 | 正式 SQL 的符號、引號、emoji、參數綁定無萬用字元擴張；NUL、錯誤解碼 400；圖片 URL 靜態檢驗、防 XSS／SSRF 與零外連。 | [CAT-QA-08](qa-test-plan.md#cat-qa-08)、[CAT-QA-11](qa-test-plan.md#cat-qa-11)、[CAT-QA-19](qa-test-plan.md#cat-qa-19) | 設計 §2.3、5.1–5.3、6.2；API 查詢與圖片 |
| CAT-NFR-003 | P0b 百萬規格端到端 p95 < 300 ms、硬體與分布可重現；引擎切換保留查詢路徑、參數、排序分頁、回應與錯誤契約。 | [CAT-QA-10](qa-test-plan.md#cat-qa-10)、[CAT-QA-11](qa-test-plan.md#cat-qa-11)、[CAT-QA-12](qa-test-plan.md#cat-qa-12)、[CAT-QA-22](qa-test-plan.md#cat-qa-22) | 設計 §5.7；平台 §十；API searchProducts |
| CAT-NFR-004 | RFC 9457、code／correlationId；輸入 400、401、403（含停權）、404、版本與狀態及十種目錄業務衝突、庫存失敗 503；P2 跨賣家 404。 | [CAT-QA-02](qa-test-plan.md#cat-qa-02)、[CAT-QA-03](qa-test-plan.md#cat-qa-03)、[CAT-QA-04](qa-test-plan.md#cat-qa-04)、[CAT-QA-06](qa-test-plan.md#cat-qa-06)、[CAT-QA-08](qa-test-plan.md#cat-qa-08)、[CAT-QA-09](qa-test-plan.md#cat-qa-09)、[CAT-QA-12](qa-test-plan.md#cat-qa-12)、[CAT-QA-15](qa-test-plan.md#cat-qa-15)、[CAT-QA-16](qa-test-plan.md#cat-qa-16)、[CAT-QA-18](qa-test-plan.md#cat-qa-18)、[CAT-QA-19](qa-test-plan.md#cat-qa-19)、[CAT-QA-20](qa-test-plan.md#cat-qa-20)、[CAT-QA-24](qa-test-plan.md#cat-qa-24) | 設計 §4.1、6.5；API 錯誤表；平台 §六 |
| CAT-NFR-005 | OpenTelemetry／LGTM 串接；失敗、待投遞數、最老延遲、改價頻率／幅度、下架與封存、搜尋 5xx／p95，告警與修復追蹤。 | [CAT-QA-13](qa-test-plan.md#cat-qa-13)、[CAT-QA-18](qa-test-plan.md#cat-qa-18)、[CAT-QA-23](qa-test-plan.md#cat-qa-23)、[CAT-QA-24](qa-test-plan.md#cat-qa-24) | 設計 §8.2；PRD §四告警表 |
