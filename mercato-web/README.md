# mercato-web

mercato 的前端工作區（pnpm workspace）。技術選型與登入、CORS 決策見 [ADR-0013](../docs/adr/ADR-0013-admin-frontend-stack-and-browser-auth.md)，畫面規格見 [IAM UI Spec](../docs/iam/ui-spec.md)。

| 路徑 | 內容 |
| :--- | :--- |
| `apps/admin` | 後台（React + Vite SPA） |
| `packages/api-client` | 由 [`iam-openapi.yaml`](../docs/api/iam-openapi.yaml) 產生的型別與 `openapi-fetch` client |

**目前狀態**：只有骨架。各頁面是空頁面，**登入流程尚未實作**。

## 環境需求

- Node.js 24 LTS（24.15 以上）
- pnpm 版本由 `package.json` 的 `packageManager` 指定；執行一次 `corepack enable` 即可使用

## 開始

在本目錄執行：

```sh
pnpm install
pnpm dev:fake   # 使用假身分開發頁面
pnpm dev        # 呼叫真正的 GET /api/v1/admin/me
```

一律開啟 <http://localhost:5173>，不要用 `127.0.0.1`。5173 被占用時會直接失敗，不會換埠。`/api` 代理到 `http://localhost:8080`，前端只用相對路徑 `/api/v1/...`。

- `dev:fake`：`useCurrentStaff()` 由 `src/test/FakeCurrentStaffProvider.tsx` 提供，預設擁有後台畫面的全部權限。它**只替換身分**，其他 API 請求仍送到後端，且沒有 Token，會收到 `401`。正式建置不含假身分。
- `dev`：登入完成前沒有 Token，畫面會停在「無法載入你的權限。」。

## 檢查

CI 依序執行下列指令：

```sh
pnpm install --frozen-lockfile
pnpm check:api    # 產生檔是否和 OpenAPI 一致
pnpm lint
pnpm typecheck
pnpm test
pnpm build
```

## 改了 API 契約

```sh
pnpm generate:api
```

提交 `packages/api-client/src/generated/`。產生檔不可手改，也不要手寫 API 型別。

## 新增頁面

1. 在 `apps/admin/src/app/pages.ts` 加路徑、標題與需要的權限點。
2. 在 `src/features/<功能>/` 寫頁面，並在 `src/app/routes.tsx` 對應。
3. 依權限點判斷（`useCurrentStaff().can(...)`），不可比對角色名稱。
4. 網址、日誌與錯誤回報不可出現 Email。

測試用 Vitest、Testing Library 與 MSW。沒有宣告的請求會讓測試失敗；`src/test/renderApp.tsx` 可直接開啟指定網址。
