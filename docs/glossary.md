# 名詞解釋

本文件說明專案中常見的名詞，依領域分節，方便團隊對照閱讀。

## 商品目錄（SPU／SKU）

依據：[商品目錄與搜尋設計 2.1 狀態圖](design/catalog-search.md#21-狀態圖)、[2.2 欄位規則](design/catalog-search.md#22-欄位規則)。

| 名詞 | 說明 |
| --- | --- |
| **SPU（Standard Product Unit）** | 商品，例如「純棉 T 恤」。包含標題、描述、分類、品牌、`seller_id` 與狀態，本身不帶價格。 |
| **SKU（Stock Keeping Unit）** | 商品規格，也就是實際可以販售的單位，例如「純棉 T 恤／黑色／L」。包含規格屬性（例如顏色、尺寸）、價格與狀態。 |
| **規格屬性** | 用來區分同一個 SPU 底下不同 SKU 的欄位，例如顏色、尺寸。 |
| **單一規格商品** | 沒有顏色、尺寸等選項的商品，仍是 1 個 SPU 搭配 1 個 SKU。 |
| **SPU 狀態** | `DRAFT`（草稿）、`ACTIVE`（上架）、`INACTIVE`（下架）、`ARCHIVED`（封存，終態，不能再上架）；P2 再加入 `PENDING_REVIEW`（待審核）與 `SUSPENDED`（停權）。 |
| **SKU 狀態** | `ACTIVE`（可售）、`INACTIVE`（停售）。 |

* **上架條件**：SPU 至少要有一個可售（`ACTIVE`）的 SKU，而且要有主圖，才能轉為 `ACTIVE`。
* **價格**：設在 SKU 上，只收新台幣（TWD）。資料庫、事件與 API 一律以最小單位「分」表示，必須是 100 的倍數，範圍為 1 元至 1 億元（`100` 至 `10,000,000,000` 分）；只有畫面換算成元顯示。
* **賣家（`seller_id`）**：屬於 SPU，建立後不可改；每個 SKU 帶一份相同的賣家副本。
* **改價**：只影響之後新建立的結帳，不影響已建立的結帳。

## 身分與授權（Keycloak）

### 基本概念

| 名詞 | 說明 |
| --- | --- |
| **Keycloak** | 開源的身分與存取管理（IAM）服務，負責登入、發放 token、管理使用者與角色、提供 SSO。 |
| **OIDC（OpenID Connect）** | 建立在 OAuth 2.0 之上的身分驗證協定，用來確認「使用者是誰」。 |
| **OAuth 2.0** | 授權框架，讓應用程式在取得授權後代表使用者存取資源，本身不負責確認身分。 |
| **SSO（單一登入）** | 使用者只需登入一次，即可存取同一身分體系下的多個應用程式。 |

### 架構元件

本專案中 Keycloak 只負責確認身分；角色與權限以 `mercato_iam` 資料庫為準，token 內的角色**不用於授權**。依據：[ADR-0008：身分與授權邊界](adr/ADR-0008-identity-and-authorization-boundary.md)。

| 名詞 | 說明 |
| --- | --- |
| **Realm** | Keycloak 中彼此獨立的一組空間，包含自己的使用者、角色、client 與設定。 |
| **Client** | 接入 Keycloak 的應用程式。分為 **公開型 client**（SPA、手機 App，不保存 secret）與 **機密型 client**（後端服務，持有 client secret）。 |
| **Client Secret** | 機密型 client 與 Keycloak 之間使用的密碼，不可放在前端或版本控制中。 |
| **Redirect URI** | 登入完成後，Keycloak 允許導回的應用程式網址，必須事先在 client 設定中登錄。 |
| **使用者（User）** | 可以登入的帳號，可直接建立於 Keycloak，或由外部來源匯入。 |
| **角色（Role）** | 用來區分使用者權限的標籤，例如 `admin`、`user`。本專案的授權不使用 Keycloak 角色，改讀 `mercato_iam`。 |
| **聯邦（Identity Federation）** | 將 LDAP、Active Directory 或社群帳號（Google、GitHub 等）接入 Keycloak，由外部來源驗證身分。 |

### Token

| 名詞 | 說明 |
| --- | --- |
| **ID Token** | 證明使用者身分的 token，內含使用者基本資訊，供前端顯示使用，不應用來呼叫 API。 |
| **Access Token** | 用來呼叫 API 的 token，通常是 JWT，請求時放在 `Authorization: Bearer <token>` 標頭中。 |
| **Refresh Token** | 用來在 access token 過期後換取新 token，不需要使用者重新登入。 |
| **JWT（JSON Web Token）** | 由標頭、內容（claims）與簽章三段組成的 token 格式，可由 API 本地驗證。 |
| **JWKS** | Keycloak 公開的金鑰集合（`/protocol/openid-connect/certs`），API 用來驗證 JWT 簽章。 |
| **Claims** | JWT 內容中的欄位，例如 `sub`（使用者 ID）、`exp`（到期時間）、`roles`。 |
| **`iss`（Issuer）** | token 的發行者，應與 Keycloak 的 realm 網址一致。 |
| **`aud`（Audience）** | token 的目標受眾，API 驗證時應確認自己在內。 |

### 授權流程

依據：[ADR-0008：身分與授權邊界](adr/ADR-0008-identity-and-authorization-boundary.md)。

| 名詞 | 說明 |
| --- | --- |
| **Authorization Code Flow** | 應用程式先取得一次性 `code`，再直接向 Keycloak 以 `code` 換取 token（本專案的後台 SPA 在瀏覽器中交換），是目前最建議的網頁登入流程。 |
| **PKCE（Proof Key for Code Exchange）** | Authorization Code 的延伸，用 `code_verifier` 與 `code_challenge` 防止授權碼被截取，適用於 SPA 與手機 App。 |
| **Client Credentials Flow** | 服務對服務的授權方式，沒有使用者參與，直接以 client ID 與 secret 取得 token。 |
| **MFA（多因素驗證）** | 登入時除了密碼，還需要另一種驗證因素，例如 OTP。 |

### 常見端點

| 端點 | 用途 |
| --- | --- |
| `/realms/{realm}/protocol/openid-connect/auth` | 登入頁面，接收授權請求。 |
| `/realms/{realm}/protocol/openid-connect/token` | 用 code 或 refresh token 換取 token。 |
| `/realms/{realm}/protocol/openid-connect/certs` | 取得 JWKS 公鑰。 |
| `/realms/{realm}/protocol/openid-connect/logout` | 登出並結束 Keycloak 工作階段。 |
