# 模組二商品後台前端（CAT-UI-A01～A07）真實前後端 E2E 驗收紀錄

2027-01-02 UTC，QA 驗收。基準 `origin/main` `f27737429fa78657487354ecb4ad82dd02f5a895`（`f277374`，包含商品後台前端三波實作 PR #92 `8ad4e51`、PR #95 `33678b4`、PR #101 `0f5d89b`）。[UI 規格](../../catalog/ui-spec.md)｜[驗收計畫](../../catalog/qa-test-plan.md)｜[RTM](../../catalog/qa-rtm.md)｜[後端初驗](../catalog-632170d/README.md)｜[CAT-QA-23 重驗](../catalog-ed6e4da/README.md)

**結論：模組二商品後台前端（`CAT-UI-A01`～`CAT-UI-A07` 與後台權限守衛）真實前後端 E2E 32/32 項全數通過，零缺陷。** 買家前台（`CAT-UI-B01`～`B02`）與跨模組結帳／購物車／訂單項目仍屬未到階段。本紀錄已去敏，僅使用合成測試帳號（`@example.invalid`），不含任何真實信箱、密碼、Token 或密鑰。

---

## 一、隔離環境與測試方法

- **後端建置**：於 `f27737429fa78657487354ecb4ad82dd02f5a895` 使用 JDK 25、Maven wrapper 執行 `-pl app -am -DskipTests package`，產出 `mercato-app-0.1.0-SNAPSHOT-exec.jar`。
- **隔離堆疊（專案名 `qacatui`）**：建立獨立容器、網路與資料卷，僅綁定 `127.0.0.1`，完全不占用 `8080`／`5173`／`8180` 且不觸碰既有 `mercato-*` 容器與資料：
  - PostgreSQL 18.7（`qacatui-postgres`，`127.0.0.1:25435`，正式 Flyway migration）
  - Redis 7（`qacatui-redis`，`127.0.0.1:26385`）
  - Keycloak 26.8.4（`qacatui-keycloak`，`127.0.0.1:28185`／管理埠 `29005`，測試 realm 副本含 `http://localhost:25175/*` redirect URI）
  - 後端 `mercato-core`：`127.0.0.1:28895`，啟動參數 `MERCATO_AUTHORIZATION_SOURCE=database`、`MERCATO_IAM_ADMIN_API_ENABLED=true`、`MERCATO_IAM_SYNC_ENABLED=true`
  - 前端 `mercato-web`（`@mercato/admin`）：以 `VITE_OIDC_AUTHORITY=http://localhost:28185/realms/mercato-staff` 執行正式 `vite build`，於 `http://localhost:25175` 提供 SPA 並將 `/api` 反向代理至 `http://127.0.0.1:28895`
- **瀏覽器自動化**：使用真實 Headless Chrome（Playwright `playwright-core`），透過前端實際導向 Keycloak 完成 OIDC Authorization Code + PKCE S256 登入，操作真實後端 API。
- **合成測試帳號與資料庫權限矩陣（`AUTHORIZATION_SOURCE=database`）**：
  - `qa-superadmin@example.invalid`（`SUPER_ADMIN`：具備全部目錄權限）
  - `qa-no-catalog@example.invalid`（`QA_NO_CATALOG`：`iam:self:read`、`iam:account:read`，無任何目錄權限）
  - `qa-cat-only@example.invalid`（`QA_CAT_ONLY`：`iam:self:read`、`catalog:category:write`）
  - `qa-cat-reader@example.invalid`（`QA_CAT_READER`：`iam:self:read`、`catalog:product:read`）
  - `qa-cat-writer@example.invalid`（`QA_CAT_WRITER`：`iam:self:read`、`catalog:product:read`、`catalog:product:write`，無 `publish` 與 `category:write`）

---

## 二、真實前後端瀏覽器 E2E 實測結果（32/32 通過）

### 1. 登入、權限守衛與導覽列（6/6 通過）

| 編號 | 項目 | 判定 | 實測步驟與結果 |
|---|---|---|---|
| AUTH-01 | Keycloak OIDC 實機登入 | 通過 | 開啟 `http://localhost:25175/categories` 自動導向 `localhost:28185` Keycloak 登入頁，以合成 `qa-superadmin` 帳密登入後回跳後台並以資料庫授權呼叫 `/api/v1/admin/*` 成功。 |
| PERM-01 | 完整權限導覽列（`SUPER_ADMIN`） | 通過 | 導覽列同時顯示「商品管理」與「分類管理」，各操作按鈕皆正常呈現。 |
| PERM-02 | 無目錄權限守衛（`QA_NO_CATALOG`） | 通過 | 導覽列隱藏「商品管理」與「分類管理」；直接開啟 `/products`、`/products/new`、`/categories` 皆整頁顯示「你沒有權限檢視這個頁面。」。 |
| PERM-03 | 僅 `catalog:category:write`（`QA_CAT_ONLY`） | 通過 | 導覽列僅顯示「分類管理」、隱藏「商品管理」；分類樹隱藏「查看商品」連結；直連 `/products` 整頁顯示無權限。 |
| PERM-04 | 僅 `catalog:product:read`（`QA_CAT_READER`） | 通過 | 導覽列僅顯示「商品管理」、隱藏「分類管理」；清單隱藏「建立商品」；詳情頁唯讀（隱藏「編輯」「新增規格」「改價」「下架」「封存」）；直連 `/products/new` 與 `/categories` 皆顯示無權限。 |
| PERM-05 | 僅 `read + write` 無 `publish`（`QA_CAT_WRITER`） | 通過 | 導覽列顯示「商品管理」、隱藏「分類管理」；商品頁顯示「建立商品」「編輯」「改價」，隱藏「下架」「封存」「停售」；直連 `/categories` 顯示無權限。 |

### 2. `CAT-UI-A07` 分類管理（8/8 通過）

| 編號 | 項目 | 判定 | 實測步驟與結果 |
|---|---|---|---|
| A07-01 | 建立三層分類樹與第 3 層限制 | 通過 | 依序建立根分類 `QA電子` → 第 2 層 `QA影音` → 第 3 層 `QA耳機`；確認第 3 層隱藏「新增子分類」按鈕。 |
| A07-02 | 未儲存變更離開提示 | 通過 | 開啟更名對話框並修改名稱，按「取消」觸發確認提示「有尚未儲存的變更，確定要放棄嗎？」；取消留在對話框、確認則關閉。 |
| A07-03 | 分類更名與選填原因 | 通過 | 更名並填寫選填原因，儲存後顯示「分類已更名，用分類名稱搜尋的結果約數秒後更新。」且樹狀列表即時更新。 |
| A07-04 | `409 VERSION_CONFLICT` 衝突比較與重送 | 通過 | 瀏覽器開啟更名對話框固定舊版本後，另由後端 API 並行更新為新版本；送出收到 `409` 後顯示「分類已被更新」及「目前的內容／你輸入的內容」比較表，手動點擊「用我的內容再送一次」成功更新。 |
| A07-05 | 網路中斷恢復處理 | 通過 | 送出更名 `PUT` 時以路由中斷模擬斷線；前端不自動重送，自動重新載入最新清單並呈現比較表供使用者決定。 |
| A07-06 | 刪除含有子分類之節點 | 通過 | 對含有子分類的 `QA電子` 點擊「刪除」，不開啟刪除確認框，直接提示「請先刪除底下的子分類。」。 |
| A07-07 | 刪除空葉分類 | 通過 | 刪除無子分類且無商品的葉節點，後端回 `204`，畫面顯示「分類已刪除。」並自樹狀列表移除。 |
| A07-08 | 刪除受商品引用之分類（`409`） | 通過 | 刪除已有商品掛載的 `QA耳機`，收到 `409 CATEGORY_HAS_PRODUCTS`，顯示「這個分類底下有商品（含草稿、已下架或已封存），不能刪除。請先把商品移到其他分類。」並提供「查看商品」連結。 |

### 3. `CAT-UI-A02` 建立商品與 `CAT-UI-A03` 商品詳情／編輯（6/6 通過）

| 編號 | 項目 | 判定 | 實測步驟與結果 |
|---|---|---|---|
| A02-01 | `A02` 未儲存變更離頁提示 | 通過 | 於建立商品頁輸入名稱後點「取消」，觸發「有未儲存的變更，確定要離開嗎？」；拒絕離開則留在 `/products/new`。 |
| A02-02 | 建立草稿導向 `A03` 與金額換算 | 通過 | 建立含名稱、品牌、葉分類、多行描述、主圖 URL、屬性「顏色」與售價 `1290` 元 SKU 之草稿；建立成功導向 `A03`，顯示「商品已建立為草稿，買家還看不到。」及格式化金額 `NT$1,290`。 |
| A03-01 | 草稿提示重整頁面後不重複出現 | 通過 | 於草稿詳情頁執行瀏覽器整頁重新整理（`reload`），頁面重載後確認「商品已建立為草稿，買家還看不到。」不再出現。 |
| A03-02 | `A03` 編輯基本資料未儲存離頁提示 | 通過 | 進入「編輯基本資料」修改名稱後點「取消」，觸發「有未儲存的變更，確定要離開嗎？」；拒絕離開則保留編輯表單。 |
| A03-03 | `expectedVersion` `409` 樂觀鎖衝突與手動重送 | 通過 | 開啟基本資料編輯表單固定舊版本後，並行透過 API 更新商品名稱使版本遞增；送出收到 `409 VERSION_CONFLICT` 後顯示「商品已被更新」與新舊值比較表，點擊「用我的內容再送一次」成功以最新版本儲存。 |
| A03-04 | 草稿直接上架後草稿提示即時消失 | 通過 | 建立第二件草稿導向 `A03` 見到草稿提示後，未重整即直接執行上架；狀態轉為「上架中」且草稿提示立即消失。 |

### 4. `CAT-UI-A04`～`A06` SKU、改價與生命週期（8/8 通過）

| 編號 | 項目 | 判定 | 實測步驟與結果 |
|---|---|---|---|
| A04-01 | `A04` 新增 SKU | 通過 | 於詳情頁開啟「新增規格」，輸入新貨號、屬性值與整數元售價 `1590`，送出後詳情表即時出現新 SKU 與 `NT$1,590`。 |
| A04-02 | `A04` 編輯 SKU | 通過 | 開啟該 SKU 的「編輯規格」修改屬性值，儲存後詳情表即時同步新規格名稱。 |
| A05-01 | `A05` SKU 改價與詳情同步 | 通過 | 開啟「改價」將售價由 `1290` 改為 `1190` 並填寫選填原因，送出後顯示「QA-HP-BLK-01 的售價已改為 NT$1,190。」且詳情表售價即時更新為 `NT$1,190`。 |
| A06-01 | `A06` 商品上架 | 通過 | 點擊「上架」並於對話框「確認上架」，詳情頁狀態即時更新為「上架中」且按鈕切換為「下架」。 |
| A06-02 | `A06` SKU 停售 | 通過 | 對第二個 SKU 點擊「停售」並「確認停售」，該列狀態即時更新為「停售」且按鈕切換為「恢復可售」。 |
| A06-03 | `A06` SKU 恢復可售 | 通過 | 點擊「恢復可售」，不開確認框直接送出並將該列狀態即時同步回「可售」。 |
| A06-04 | `A06` 商品下架（必填原因） | 通過 | 點擊「下架」，填入原因後「確認下架」，狀態即時更新為「已下架」。 |
| A06-05 | `A06` 商品封存（不可逆確認與終態限制） | 通過 | 點擊「封存」，確認對話框顯示不可逆警語「封存後【無法恢復】」並必填原因；確認後狀態更新為「已封存（不可恢復）」，詳情頁僅保留「更改分類」，隱藏「上架」「新增規格」等寫入／發佈操作。 |

### 5. `CAT-UI-A01` 商品清單篩選與分頁（4/4 通過）

| 編號 | 項目 | 判定 | 實測步驟與結果 |
|---|---|---|---|
| A01-01 | 游標分頁「載入更多」 | 通過 | 準備 25 筆商品；首頁顯示 20 筆並顯示「載入更多」，點擊後載入剩餘 5 筆（共 25 筆無重複）並隱藏「載入更多」。 |
| A01-02 | 依狀態篩選 | 通過 | 選取狀態「上架中」查詢，精準回傳 2 筆上架商品。 |
| A01-03 | 依父分類篩選（含子分類） | 通過 | 選取根分類 `QA電子` 查詢，命中掛載於第 3 層 `QA耳機` 下的全部 3 筆商品（含已封存與上架中）。 |
| A01-04 | 依完整貨號篩選（不分大小寫） | 通過 | 輸入小寫完整貨號 `qa-act-99` 查詢，精準命中 1 筆對應商品（貨號 `QA-ACT-99`）。 |

---

## 三、前端建置與既有測試佐證（`mercato-web`）

於 `f277374` 執行完整前端檢查與測試：

| 檢查項目 | 指令 | 結果 |
|---|---|---|
| OpenAPI 產生檔一致性 | `corepack pnpm --filter @mercato/api-client check:generated` | 通過（`iam.ts`、`catalog.ts`） |
| ESLint | `corepack pnpm exec eslint . --max-warnings 0` | 通過（0 errors, 0 warnings） |
| TypeScript 型別檢查 | `corepack pnpm -r typecheck` | 通過 |
| 單元／元件測試 | `corepack pnpm -r test`（Vitest） | 通過（15 個測試檔、250 個測試全過、0 skipped） |
| 正式建置 | `corepack pnpm -r build`（Vite） | 通過 |

---

## 四、隔離環境清理確認

驗收結束後已完成全面清理並複驗：

- 已終止自建後端（`28895`）與前端代理伺服器（`25175`），確認 `25175` 與 `28895` 監聽埠數為 `0`。
- 已執行 `docker compose -p qacatui down -v --remove-orphans`，移除 3 個自建容器（`qacatui-postgres`、`qacatui-redis`、`qacatui-keycloak`）、3 個資料卷與 1 個網路；以名稱篩選 `qacatui` 之容器、資料卷、網路皆為空。
- 已刪除暫存測試腳本與建置暫存目錄。
- 確認既有 `mercato-*` 容器（`mercato-postgres`、`mercato-redis`、`mercato-keycloak`、`mercato-otel-lgtm`、`mercato-local-mailpit-1`、`mercato-local-iam-prometheus-1`）狀態均未受任何影響。
