# 商品目錄與搜尋驗收計畫

原計畫基準為遠端 main 的 `17f1718`。實測結果與證據見：[需求追蹤矩陣](qa-rtm.md)｜[632170d 後端驗收紀錄](../qa/catalog-632170d/README.md)（CAT-QA-01～20 通過，CAT-QA-23 原失敗）｜[ed6e4da CAT-QA-23 重驗紀錄](../qa/catalog-ed6e4da/README.md)（含 `47dd2fe` 事件追蹤與 `ed6e4da` Loki 匯出重驗通過）｜[f277374 後台前端驗收紀錄](../qa/catalog-ui-f277374/README.md)（`CAT-UI-A01`～`A07` 與後台權限守衛實測 37 項全數通過；其餘項目見[未實機測試的項目](../qa/catalog-ui-f277374/README.md#untested-items)）。買家前台畫面子條件、跨模組結帳／購物車／訂單項目、CAT-QA-21／22／24 與 Kafka 消費端接續追蹤仍屬未到階段。設計中的 PostgreSQL 原型與既有測試只供選取回歸範圍，不能代替各階段交付版實測。

## 執行與紀錄

| 階段 | 環境與資料 | 執行與門檻 |
|---|---|---|
| 文件核對 | 對照 [PRD §三、四、七](prd-srs.md)、[設計 §十二](../design/catalog-search.md)、[ADR-0011](../adr/ADR-0011-product-aggregate-boundary.md)、[OpenAPI](../api/catalog-search-openapi.yaml)、[DB 設計](db-schema.md)、[UI 規格](ui-spec.md)、[mercato.md](../mercato.md) | 核對 10 條 FR、5 條 NFR 及其子條件，每個案例可回查來源。規格差異列於末節。 |
| P0a 整合 | 隔離的 PostgreSQL 18.7、正式 Flyway、候選版模組與 HTTP 服務、Outbox／Inbox、IAM 與庫存；兩條獨立交易連線、可控時鐘、可暫停的 Relay。使用固定自營賣家、三層分類及另一空葉、單／多 SKU、不同權限測試帳號。 | 執行 CAT-QA-01～20、23 的當期部分；單核對 SQL 草稿或 mock 無法驗收 DB、鎖與交易。硬性預期逐項符合，正常同步 5 秒內；失敗附缺陷與重驗證據。 |
| P0b | PostgreSQL 對照組、OpenSearch、相同資料與買家用戶端 | CAT-QA-22 完成百萬規格與契約驗證。 |
| P1／P2 | Nuxt／React、可控 CDN／ISR 與 Webhook、測試物件儲存及分賣家帳號 | 於 UI 交付時補跑畫面部分；CAT-QA-21 量測 HTML 與回源，P1 驗事件清除。CAT-QA-24 依實際交付階段驗收。 |

每次執行記錄案例 ID、commit、環境版本、種子、操作者、UTC 時間、步驟、實際值、證據位置及通過／失敗／受阻。以同一 correlationId 串起 HTTP、DB 與日誌，併發案例另記每方鎖與提交順序。缺測、缺證據或待裁定的子條件保留待驗；需由該階段責任人處理後才簽收。

## 驗收案例

下列 409 名稱均指回應的業務 code；所有錯誤共用 CAT-QA-19 的格式檢查。

<a id="cat-qa-01"></a>

### CAT-QA-01 商品建檔與規格

- **前提與步驟**　建立零 SKU 草稿、無屬性單 SKU 及多規格商品。逐項比對標題、描述、品牌、葉分類、圖片、狀態與固定自營 sellerId，以及 SKU 貨號、價格、屬性、圖片、狀態。
- **預期**　後台回完整聚合；零 SKU 可存草稿，單規格仍有 SKU。SKU 繼承賣家，建立後不可改（含零 SKU）。specName 依輸入順序以 ` / ` 連接值，無屬性為空；SKU 無獨立 version。
- **可查證據**　建立請求、201 快照、SPU 與 SKU 列。

<a id="cat-qa-02"></a>

### CAT-QA-02 數量、維度與貨號

- **前提與步驟**　分別送 100／101 個 SKU（含停售）、0／5／6 組屬性；貨號用合法 1／64 字、空、65 字及非法字元。建立時及後續新增／編輯時，交換屬性順序、改大小寫與空白、重複貨號；在同商品只留一個或至少兩個 SKU 時增減／改名維度。
- **預期**　上限內接受，超量或貨號不合 `^[A-Za-z0-9._-]{1,64}$` 回 400；同賣家跨商品重號回 SKU_CODE_EXISTS。單 SKU 可改維度，多 SKU 含停售必須同名集合，否則 SKU_SPEC_NAMES_MISMATCH；正規化後組合重複（含兩個無屬性）回 SKU_SPEC_DUPLICATE，均為 409。
- **可查證據**　輸入組合表、HTTP、失敗前後列數。

<a id="cat-qa-03"></a>

### CAT-QA-03 生命週期與最後可售規格

- **前提與步驟**　分別從 DRAFT、INACTIVE、ACTIVE 開始；有主圖且有可售 SKU 時上架、下架再上架，三態各封存一次。分開移除全部可售 SKU 或主圖再上架；上架中停售最後一個，先下架再停售、再啟用。
- **預期**　合法轉換成功；草稿下架回 INVALID_STATUS_TRANSITION；缺可售 SKU／主圖各回 NO_ACTIVE_SKU／PRIMARY_IMAGE_REQUIRED；架上最後一個回 LAST_ACTIVE_SKU；下架後可停售。核對 OpenAPI 與路由，草稿在內的 SPU、SKU 均無實體刪除入口。
- **可查證據**　前後狀態表、路由清單、HTTP 與事件版本。

<a id="cat-qa-04"></a>

### CAT-QA-04 封存終態逐端點

- **前提與步驟**　封存後各以合法欄位與新版本呼叫 publish、unpublish、archive、基本資料 PUT、SKU 新增、SKU PUT、price、activate、deactivate。基本資料另測只換葉分類及同時換分類與名稱。
- **預期**　各拒絕項回 409 INVALID_STATUS_TRANSITION，含再次封存與混改；只有保留其餘欄位的換葉分類成功，版本加一、寫審計；封存仍不可見。
- **可查證據**　每個 operationId 的請求／回應、聚合快照、審計。

<a id="cat-qa-05"></a>

### CAT-QA-05 售價與歷史成交

- **前提與步驟**　已有訂單時，以 TWD 設 100、10,000,000,000 分，再試 0、負值、101、10,000,000,100、非 TWD；改價後重讀舊訂單並發起新結帳。
- **預期**　兩端點接受，其餘 400；單一基礎售價在 DB、事件、API 同為分；畫面輸入整數元並換算。實際變價才加 priceVersion。舊單單價、總額維持原值，新結帳按新價。
- **可查證據**　寫入與事件 JSON、兩次結帳與舊單明細。

<a id="cat-qa-06"></a>

### CAT-QA-06 分類樹

- **前提與步驟**　由營運建立 1、2、3、4 層；在根與同父節點建立／更名為正規化同名；於葉／非葉掛一個商品、於已有商品節點增子。分別刪有子、有草稿／下架／封存商品的分類，移走最後一件後再刪。
- **預期**　1～3 層成功，淺葉也可掛；第四層 400。同層重名 CATEGORY_NAME_EXISTS，非葉掛載 CATEGORY_NOT_LEAF，有商品增子或刪除 CATEGORY_HAS_PRODUCTS，有子刪除 CATEGORY_HAS_CHILDREN（409）。空葉可刪，清單父先子後；P0 每件單一葉。
- **可查證據**　分類樹、HTTP、外鍵與分類版本。

<a id="cat-qa-07"></a>

### CAT-QA-07 分類鎖與反序貨號

- **前提與步驟**　用兩個連線鎖同一空葉，強制掛商品先／增子先，再排掛商品先／刪分類先。另以相反順序並行建立同賣家貨號 A、B 與 B、A，屬性各異。
- **預期**　掛先則增子或刪除回 CATEGORY_HAS_PRODUCTS；增子先則掛載回 CATEGORY_NOT_LEAF；刪先則引用不存在分類回 400。反序貨號只提交一組，另一組回 409、無死鎖及半份商品，顯示順序仍按請求。
- **可查證據**　雙交易時序、鎖等待、提交後分類／商品／SKU 與 position。

<a id="cat-qa-08"></a>

### CAT-QA-08 圖片清單與靜態 URL

- **前提與步驟**　草稿送 0／1／10／11 張及非空清單 0／1／2 主圖；架上清空圖片；SKU 含或略去一張圖。合法 HTTPS 域名測預設埠與 443、長度 2048／2049。逐項送 http、javascript、data、帳密、非 443、IPv4、IPv6、127.0.0.0x1、2130706433、169.254.169.254、localhost、foo.localhost、*.local、*.internal、結尾句點、空白、反斜線及控制字元。
- **預期**　合法 URL 原樣回傳；非空清單須恰一主圖，超量、格式或 URL 不合回 400；上架中清空回 409 PRIMARY_IMAGE_REQUIRED。後端無 DNS／HTTP 外連；前後台圖片 no-referrer、破圖用佔位圖，SKU 缺圖可用主圖。
- **可查證據**　HTTP 矩陣、隔離環境 DNS／出口紀錄、DOM 與畫面。

<a id="cat-qa-09"></a>

### CAT-QA-09 可見性、價格區間與即時庫存

- **前提與步驟**　混合各 SPU 狀態、停售低價 SKU；架上商品設全零、缺庫存列或一個可售 SKU 有貨。查列表、PDP、availability，另中斷庫存依賴。
- **預期**　僅架上且有可售 SKU 的商品可見；其餘與不存在 PDP 同為 404。詳情僅可售規格，不揭貨號；列表 min/max 只計可售 SKU，同價顯示單價。全缺貨仍顯示「暫時缺貨」，有可用量才 inStock。搜尋查庫存失敗回 503 SERVICE_UNAVAILABLE；詳情本體無庫存，另查 1～100 個 SKU，去重、不存在回 false、無數量；畫面呈現載入及失敗。
- **可查證據**　卡片、詳情與庫存回應、inventory 呼叫及錯誤紀錄。

<a id="cat-qa-10"></a>

### CAT-QA-10 關鍵字、篩選與排序

- **前提與步驟**　在標題、品牌、祖先／葉分類、可售／停售規格及描述各埋獨有詞。測 1／2／3 字、跨欄多詞、全半形、大小寫與繁簡。建立並列商品後組合父分類、品牌、價格上下限，以四種 sort 查同一批。
- **預期**　P0a 前四個可搜尋欄位全部詞皆須命中，排除停售值及描述；不轉繁簡。相關度依完整標題、標題含全部詞、標題＋品牌＋分類、需規格值排序，同級最新上架優先。無詞預設 NEWEST（含顯式 RELEVANCE），有詞預設 RELEVANCE；重上架 SKU 不改 SPU 上架時間。兩種價排序皆依最低可售價，最後 productId 升冪。分類含後代、不存在為空；任一可售價落閉區間即符合，範圍內無 SKU 即不符。負值或反向區間 400；卡片與詳情點品牌完整正規化比對，AT&T 與 ATT 不同；P0 無品牌清單 API。
- **可查證據**　預列命中 ID／次序、查詢參數、結果與 UI 連結（價格篩選以元轉分）。

<a id="cat-qa-11"></a>

### CAT-QA-11 最終搜尋 SQL 的輸入邊界

- **前提與步驟**　透過真實搜尋端點與交付版 PostgreSQL SQL，商品名、品牌及 keyword 分別含 `%`、`_`、反斜線 `\`、單／雙引號、標點、emoji；各測純符號及與文字混排。另用實際解碼成 NUL 的 `%00`（JSON 用 `\u0000`）、其他非法控制字元、錯誤編碼 `%zz`；合法百分號傳 `%25`。
- **預期**　keyword 符號作分隔，純符號回 200 空陣列、`100%` 同 `100`；不擴大命中或回 500。品牌完整比對保留符號；合法商品名可存取。keyword、brand、categoryId 的 NUL 及無法解碼參數均 400 INVALID_REQUEST，寫入欄位 NUL 亦拒絕。比對正式 SQL 模板、綁定與預列 ID，不能只測正規化函式。
- **可查證據**　HTTP 原始編碼、SQL 模板／綁定值、實際 ID、正式 SQL 的 EXPLAIN (ANALYZE, BUFFERS)。

<a id="cat-qa-12"></a>

### CAT-QA-12 游標逐頁無重漏

- **前提與步驟**　凍結商品、庫存與索引，建立逾 100 件、同價／同分／同時及同毫秒不同微秒資料。以四種排序與組合篩選，依序追 nextCursor 至末頁；對照由種子獨立算出的完整有序 ID。再竄改、損壞游標，或更換 keyword、分類、品牌、價格、sort。
- **預期**　預設 20、1 與 100 合法，0、負數、101 及不匹配游標回 400。列表串接與基準逐項相同、ID 唯一、末頁 nextCursor=null；時間保留微秒，游標不透明。無重漏保證限資料未變時。
- **可查證據**　每頁 ID 與游標、基準清單及差集／重複計數。

<a id="cat-qa-13"></a>

### CAT-QA-13 提交、事件與回源

- **前提與步驟**　分別改基本資料、上／下架、改價與封存，記提交至可搜尋時間；注入回滾，暫停 Relay 時讀 PDP、購物車、結帳。恢復後投遞重複與舊版本，另重放舊 schemaVersion=1 快照。
- **預期**　正常 5 秒內同步；提交一筆異動即有一筆同交易完整快照，回滾兩者皆無。topic mercato.catalog.events.v1 依 productId 分區；Inbox 去重且只採較新版本，下架／封存不被舊上架事件復活。即使索引過期，回源立即反映最新價與下架。舊事件的 sellerId 取第一 SKU（無則空）、brand 空、images 空、規格由 specName 補、skuCode 取 skuId、imageUrl 空。
- **可查證據**　提交／索引時間、Outbox、Inbox、PDP 與結帳結果、快照版本。

<a id="cat-qa-14"></a>

### CAT-QA-14 分類亂序與並行重建

- **前提與步驟**　先投刪除 v3 再投舊更名 v2；另先投商品再投新分類、後改名。留逾 500 件商品，啟動一次重建，與新增／刪分類、改價／下架交錯；批次間中斷、重跑及持續查詢。
- **預期**　墓碑 deleted=true 保留 v3，ID 不重用。商品先到可立即依分類 ID 篩選；名稱待事件才命中，更名只動 category_index。重建先鎖現有分類列再讀來源，缺列標刪且不誤刪併發新增；商品每 500 件一交易，批內先刪再讀。可查完整舊批或新批；重跑後逐 ID、版本、可見性、分類路徑與主資料對齊。部署停妥舊讀者才開封存，啟動參數可重建，無公開重建路由。
- **可查證據**　事件順序、分類墓碑、批次交易與查詢時間線、重跑前後差集。

<a id="cat-qa-15"></a>

### CAT-QA-15 上架與停售競爭

- **前提與步驟**　備妥有主圖、僅一可售 SKU 的待上架商品。兩連線讀同一 version，同時上架與停售，以屏障輪流讓每方先提交；重讀後再以新版本重送落敗操作。另於 ACTIVE 且僅兩個可售 SKU 時並行停售各一個。
- **預期**　上架先贏：ACTIVE＋一可售，重試停售回 LAST_ACTIVE_SKU；停售先贏：維持原未上架態＋零可售，重試上架回 NO_ACTIVE_SKU。舊版本競爭者回 409 VERSION_CONFLICT（附 currentVersion）。兩個 SKU 競停後架上至少留一個；按鎖後實際狀態判定 409，不綁定贏家。每次只計成功提交的版本／事件／成功審計。
- **可查證據**　兩連線鎖等待、version、HTTP、提交後 SPU／SKU 清單與事件數。

<a id="cat-qa-16"></a>

### CAT-QA-16 版本與重送

- **前提與步驟**　逐項對已存在商品的基本資料、改價、狀態、SKU 新增／編輯／啟停省略或使用舊 expectedVersion。同版本並行改不同 SKU 價格；重送成功請求，再以最新版本送相同內容。
- **預期**　缺版本 400；真正異動僅一方成功、商品版本加一；舊版本 409 VERSION_CONFLICT、details.currentVersion 正確。重讀才重試，無覆蓋；同內容新版本回 200、無加版／事件／成功審計。UI 提示「商品已被更新」、重載且保留已輸入內容。
- **可查證據**　並發回應、聚合版本、事件及 UI 操作紀錄。

<a id="cat-qa-17"></a>

### CAT-QA-17 正式 migration 與 spec_key

- **前提與步驟**　在 PG18 先套原 V1/V2；分空庫與合法非空資料（分別覆蓋 category／product／sku 有列）執行交付的 Flyway V3。空庫升級後由正式 Java 寫 SKU，再用 SQL 查 spec_key，與 DB 設計 §3.3 兩組固定向量及獨立以 UTF-8 標準化序列求出的 SQL 對照值逐字比對。另測屬性換序、全半形、Unicode 空白、非 BMP、含冒號、空規格與滿 5 組。
- **預期**　任一舊表非空即中止、回滾、保留資料並提示重設，無回填。空庫建約束與 product_image；search V3 清讀模型建 category_index。Java 按 trim→NFKC→Locale.ROOT 小寫→NFKC→空白收斂→trim、依名稱 code point 排序、以 code point 長度前綴序列化，64 位小寫 SHA-256 與 SQL 讀值／向量一致。DB 不自算正規化鍵；重複 (product_id,spec_key)、跨賣家 SKU 均被 DB 約束拒絕。
- **可查證據**　實際 migration 檔名及 checksum、Flyway history、升級前後列數、Java 原始向量／序列／SQL 實存值與唯一約束結果。空屬性的預期值為 `e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`；尺寸 L、顏色黑的序列 `2:尺寸1:l2:顏色1:黑` 對應 `47348feb4770060eaf09fee86978fe0971fdc59a9e4bbd2025f3c97e88708a1b`。

<a id="cat-qa-18"></a>

### CAT-QA-18 審計交易與原因

- **前提與步驟**　逐一執行 SPU 建立／更新／上架／下架／封存，SKU 新增／改規格／改價／停售／啟用、商品換分類、分類增改刪。下架及封存各測缺值、空白、trim 後 4／5／500／501 個 Unicode 字元（含 emoji）。注入成功審計寫入失敗、404 與 409。
- **預期**　5 與 500 完整保留，其他 400、不截斷；選填原因有值亦同。成功同交易寫 actor_id、realm、UTC、action、目標、白名單前後值、原因、correlationId；建商品含 SKU 只一筆成功審計。交易失敗無業務／成功審計／事件，業務 404／409 回滾後獨立記 DENIED＋metadata.code，400 不記。
- **可查證據**　HTTP、actor／action 對照、同 correlationId 的資料／事件／審計及回滾記錄。

<a id="cat-qa-19"></a>

### CAT-QA-19 模組邊界與錯誤契約

- **前提與步驟**　在候選版跑 ArchUnit／Spring Modulith，檢視 migration、pg_catalog 與實際查詢；由 search、cart、ordering、inventory 走正常介面。對各端點套 OpenAPI 失敗範例並查日誌。
- **預期**　禁止跨 Schema JOIN、FK 或 View 以及直接讀他模組表；search 經事件與 catalog 公開 API 重建，庫存走 inventory API。邊界違規由 CI 擋。所有失敗均為 RFC 9457 application/problem+json，HTTP 與 status、code 一致且 correlationId 可追查；400 INVALID_REQUEST、401 UNAUTHENTICATED、403 FORBIDDEN／ACCOUNT_NOT_ACTIVE、404 NOT_FOUND、各業務 409、依賴失敗 503 均對表。
- **可查證據**　CI 報表、SQL／依賴圖、逐錯誤回應與關聯日誌。

<a id="cat-qa-20"></a>

### CAT-QA-20 權限及頁面入口

- **前提與步驟**　訪客與買家讀分類、列表、詳情、庫存；以無效 token、跨 realm、停權、staff 缺任一權限及擁有該權限者測後台。後台按 status、含後代 categoryId、完整大小寫不敏感 skuCode 查各狀態。
- **預期**　買家匿名 GET 可用；無效 token 401；跨 realm 或缺點 403 FORBIDDEN、非 ACTIVE 帳號 403 ACCOUNT_NOT_ACTIVE。依 catalog:product:read／write／publish 與 catalog:category:write 分別授權，後台含停售與貨號；前端依 permissions 顯示、後端重驗。角色授予差異見下節。
- **可查證據**　匿名／角色與權限矩陣、各端點 HTTP、前後台快照。

<a id="cat-qa-21"></a>

### CAT-QA-21 PDP HTML 60 秒與 P1 提前清除

- **前提與步驟**　於可控時鐘預熱兩件 PDP；改價與下架後，在到期前、滿 60 秒、超過 60 秒分別取 HTML。P1 使用真實商品事件另測正常 purge、延遲、失敗；每次從瀏覽器載入，含模擬回源 404、503 及選中 SKU 停售。
- **預期**　HTML 最長快取 60 秒；正常 P1 事件經 Outbox Relay → Webhook 精準提前清該頁，另一頁不受影響；延遲或失敗也不得續送超齡舊 HTML。每次載入立即以 no-store 商品 API 回源，再以新 SKU 查庫存；選項停售清除選取、404 換下架頁；重讀失敗隱藏價與庫存、提供重試且不查庫存。結帳獨立回源。
- **可查證據**　生成／失效／取頁時間、Age 或 CDN 紀錄、事件 ID／Webhook、兩頁內容、瀏覽器 HAR。

<a id="cat-qa-22"></a>

### CAT-QA-22 P0b 效能與契約切換

- **前提與步驟**　以 100 萬筆規格，固定硬體、商品與 SKU 分布、併發、預熱與採樣窗。兩引擎回放相同 API 契約；包括詞命中大分類、100 SKU／商品且 size=100，走完整庫存整合。
- **預期**　P0b 搜尋 API p95 < 300 ms。路徑、八個查詢參數、欄位型別、錯誤、分頁語意相容；新增描述全文、中文分詞與拼寫容錯以標註樣本驗證。P0a 保留正式 SQL 計畫與端到端基線。
- **可查證據**　負載腳本版本、硬體／資料分布、延遲分布、錯誤率與契約差異。

<a id="cat-qa-23"></a>

### CAT-QA-23 監控、告警與恢復

- **前提與步驟**　在測試環境暫停 Relay、模擬可重試寫入失敗與不可重試事件、修正並重送；提交大量改價／降價、下架／封存，再檢查搜尋 5xx 與延遲。
- **預期**　暫時錯誤重試；壞事件進 FAILED、阻擋同 key 後續、其他商品可繼續。LGTM 可見 FAILED／ERROR、待處理數／最老延遲、索引延遲、改價次數／降幅、狀態異動次數、搜尋 5xx／p95；依 Ops 核定門檻觸發與恢復。用 correlationId、traceparent、productId 串聯日誌與追蹤，商品／SKU／人員 ID 不作 metric label。
- **可查證據**　Grafana 時窗、告警歷史、Loki／Tempo、事件重送與積壓消退曲線。

<a id="cat-qa-24"></a>

### CAT-QA-24 後續階段驗收

- **前提與步驟**　P1 以同商品多分類／標籤、銷量／評分排序、限時限量及 Content-Type 白名單的 S3／MinIO 直傳測試；P2 用不同 seller 與平台營運測送審、核准／退回、違規下架與解除。
- **預期**　P1 媒體驗 Magic Bytes、像素及記憶體上限、去 EXIF、轉 WebP，通過才發佈；P2 接內容審核／掃毒。賣家限自身，跨賣家 404；PENDING_REVIEW／SUSPENDED 對買家不可見；平台核准上架、退回草稿，賣家不可自行解除停權狀態，強制下架原因與審計可追。促銷於後續獨立模組，歷史成交價保留。
- **可查證據**　功能交付版本、媒體處理與拒絕紀錄、角色／狀態矩陣、審計與排序樣本。

## 規格差異與依據

[PRD §二](prd-srs.md) 稱 OPS_ADMIN 為 P0 唯一商品管理角色；[設計 §6.1](../design/catalog-search.md)、[OpenAPI 授權說明](../api/catalog-search-openapi.yaml) 與 [UI §2.5](ui-spec.md) 將四個權限點授予 OPS_ADMIN、SUPER_ADMIN。CAT-QA-20 可先驗證權限點守門，兩個角色的預設授予名單列待 owner 確認。

詳情頁的 60 秒上限出自 [UI Q-11](ui-spec.md)；[mercato.md 前台渲染與第 5 項](../mercato.md) 定義商品事件觸發單頁失效，以及詳情與結帳立即回源。CAT-QA-21 分開量測 HTML 年齡、事件清除與 API 回應。
