# ADR-0013：後台前端技術與瀏覽器端 Auth／CORS

- **狀態**：Accepted
- **日期**：2026-12-30
- **對應版本 / 階段**：`mercato` v1.5.1 / P0 期間並行開發 IAM 後台畫面
- **相關文件**：
  - [ADR-0008：身分與授權邊界](ADR-0008-identity-and-authorization-boundary.md)
  - [ADR-0009：即時撤權與 Keycloak 最終同步](ADR-0009-immediate-revocation-and-keycloak-sync.md)
  - [IAM UI Spec](../iam/ui-spec.md)、[IAM OpenAPI](../api/iam-openapi.yaml)

---

## 背景與問題（Context）

IAM 的管理 API 已經可用，但帳號、角色與審計只能用 API 工具操作。owner 決定把 IAM 後台畫面提前，與 P0 後端並行開發。後台是只給員工使用的內部系統，不需要 SEO；需要先定案工具鏈，以及瀏覽器如何取得、保存與丟棄 Token。

---

## 決策（Decision）

### 前端技術

1. 同一個 repo 的 `mercato-web/`，使用 pnpm workspace；目前只有 `apps/admin` 與 `packages/api-client`。
2. Node.js 24 LTS；pnpm 版本固定在 `packageManager` 與 `engines`，`pnpm-lock.yaml` 進版控。
3. 後台是 React 19 + Vite 8 的 SPA（不用 Next.js），搭配 React Router、TanStack Query、React Hook Form + Zod、Mantine 9（繁體中文主題）與 `oidc-client-ts`。
4. TypeScript 固定 `5.9.x`：`openapi-typescript` 只支援 5.x，`typescript-eslint` 只支援 6.1 以下。
5. API 型別由 `docs/api/iam-openapi.yaml` 以 `openapi-typescript` 產生，呼叫用 `openapi-fetch`。產生檔進版控，不手寫 API 型別。
6. 功能是否可用依 `GET /api/v1/admin/me` 的 `permissions` 判斷，不寫死角色名稱；前端判斷只是輔助。

### Auth 與 CORS

登入流程本身尚未實作；下列是實作時必須遵守的規則。

**同源**

- 後端**不開 CORS**。本機由 Vite 代理 `/api` 到 `http://localhost:8080`；部署時同一個網域依路徑分流 `/api`。前端一律使用相對路徑 `/api/v1/...`。

**登入**

- 使用 `mercato-staff` realm 既有的公開 client `mercato-admin`，Authorization Code + PKCE，**強制 S256**。
- 本機網址是 `http://localhost:5173`，一律用 `localhost` 開啟（Vite `strictPort`）。

**Token 保存**

- Token 只放記憶體，**不寫入 `localStorage` 或 `sessionStorage`**。
- `sessionStorage` 只放登入往返需要的 `state`、PKCE verifier，以及不含個資的「登出進行中」標記。
- 重新整理時整頁導向 Keycloak。每個分頁各自持有 Token。

**換發與重試**

- Access Token 效期 270 秒。快到期或收到 `401` 才換發；同一分頁同時只換一次，成功後原請求重試一次。
- 寫入類請求只有明確收到 `401` 才重試；逾時或斷線不自動重送。
- 閒置 30 分鐘，或登入滿 10 小時，需要重新登入。

**登出**

- 一律經 Keycloak 登出端點並帶 `id_token_hint`。
- 登出所有裝置：`POST /api/v1/admin/me/sessions/revoke-all` 收到 `202` 後立刻登出目前裝置；其他裝置最長約 5 分鐘後失效。

**錯誤處理**

- 只依 `code` 判斷。`403 ACCOUNT_NOT_ACTIVE` 才登出；`403 FORBIDDEN` 保留登入並重讀權限；`503` 不可導向登入頁。

**個資**

- Email 不可出現在瀏覽器網址列、日誌或錯誤回報；唯一例外是 API 的查詢參數。

買家前台（`storefront`，Nuxt）的登入另案定案，本 ADR 不涵蓋。

---

## 放棄的方案與取捨理由（Alternatives Considered & Rejected）

| 放棄方案 | 放棄理由 |
| :--- | :--- |
| **Next.js** | 後台不需要伺服器渲染或 SEO，多一個要部署與維護的 Node 服務。 |
| **後端開 CORS** | 本機用代理、部署用路徑分流就能同源；開 CORS 多一份要維護的來源清單。 |
| **BFF 持有 Token（Cookie Session）** | Token 不進瀏覽器較安全，但要多一個有狀態的服務並處理 CSRF；目前以短效 Token、不落地保存控制風險。 |
| **Token 存 `localStorage`／`sessionStorage`** | 可免去重新整理時的導向，但 XSS 可直接讀走並帶出。 |
| **手寫 API 型別** | 與契約不同步時沒有任何檢查會發現。 |

---

## 影響與約束（Consequences & Guardrails）

- 重新整理會整頁導向 Keycloak；Keycloak Session 仍有效時不需重新輸入密碼。未送出的表單內容不保留。
- 每個分頁各自換發，不做跨分頁協調。目前 realm 沒有啟用 Refresh Token 輪替；要啟用時需重新檢視。
- 記憶體保存不能防止 XSS 在頁面開啟期間代替使用者呼叫 API，仍須避免注入。
- 改 OpenAPI 就要重新產生型別並提交。
- 部署設定必須讓 `/api` 與後台靜態檔同網域。

---

## 驗證方式與重新評估門檻（Verification & Revisit Triggers）

### 驗證方式

| 規則 | 把關方式 |
| :--- | :--- |
| 產生的型別未過期 | CI 的 `pnpm check:api` |
| 型別、程式風格、建置 | CI 的 `lint`、`typecheck`、`build` |
| 依權限點開放頁面 | `apps/admin` 的 Vitest 測試 |
| Auth 規則 | 尚無自動檢查；登入流程實作時補測試 |

### 重新評估門檻

- 後台改為對外部網路開放，或資安要求 Token 不得進入瀏覽器：評估 BFF。
- 前端與 API 無法部署在同一網域：重新決定 CORS。
- `openapi-typescript` 支援 TypeScript 6 以上：解除版本限制。
