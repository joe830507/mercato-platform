# Architecture Decision Records (ADR)

本目錄存放 `mercato-platform` 的架構決策紀錄（Architecture Decision Records），與單一事實來源 [mercato.md](../mercato.md) 及 [p0a-test-plan.md](../p0a-test-plan.md) 互為參照：

- `mercato.md` 定義「系統目前長什麼樣子、邊界與規格是什麼」。
- `docs/adr/` 紀錄「為何做這個取捨、放棄了哪些替代方案、哪些約束由自動化把關，以及何時應該重新評估」。

## ADR 索引

| 編號 | 標題 | 狀態 | 對應階段 | 檔案 |
| :--- | :--- | :--- | :--- | :--- |
| ADR-0001 | 統一命名規範、Schema-per-Module 與邊界強制把關 | Accepted | P0a（v1.5，批次一已合併／批次二定稿） | [ADR-0001-naming-schema-per-module-and-boundary-enforcement.md](ADR-0001-naming-schema-per-module-and-boundary-enforcement.md) |
| ADR-0002 | 模組化單體起步與微服務拆分觸發條件 | Accepted | P0a / P2（v1.3） | [ADR-0002-modular-monolith-first-and-split-criteria.md](ADR-0002-modular-monolith-first-and-split-criteria.md) |
| ADR-0003 | 防超賣採 PostgreSQL 條件式原子更新與排序防死鎖 | Accepted | P0a / P0b（v1.3） | [ADR-0003-postgresql-conditional-update-for-inventory.md](ADR-0003-postgresql-conditional-update-for-inventory.md) |
| ADR-0004 | Transactional Outbox、Idempotent Inbox 與 EventPublisher 抽象 | Accepted | P0a / P2（v1.5，PR #5、PR #15、PR #17 已合併） | [ADR-0004-transactional-outbox-and-event-publisher-abstraction.md](ADR-0004-transactional-outbox-and-event-publisher-abstraction.md) |
| ADR-0005 | 支付、逾時與取消競態仲裁及庫存單向收斂狀態機 | Accepted | P0a（v1.3） | [ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md](ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md) |
| ADR-0006 | PostgreSQL 與 OpenSearch 百萬 SKU 搜尋壓測對比 | Planned | P0b | 待 P0b 壓測數據產出後補齊 |
| ADR-0007 | Mock PSP 故障注入與 Stripe 測試模式雙金流適配設計 | Planned | P0a / P1 | Mock PSP 隔離與共用介面已由 ADR-0017 定案；Stripe 適配細節與數據待 P1 補齊 |
| ADR-0008 | 身分與授權邊界：雙 Realm、資料驅動 RBAC 與範圍模型 | Accepted | P0 / P2 | [ADR-0008-identity-and-authorization-boundary.md](ADR-0008-identity-and-authorization-boundary.md) |
| ADR-0009 | 每次請求查資料庫的即時撤權與 Keycloak 最終同步 | Accepted | P0 | [ADR-0009-immediate-revocation-and-keycloak-sync.md](ADR-0009-immediate-revocation-and-keycloak-sync.md) |
| ADR-0010 | 登入類事件以定期拉取進入審計 | Accepted | P0 | [ADR-0010-login-event-auditing.md](ADR-0010-login-event-auditing.md) |
| ADR-0011 | 商品聚合邊界：SPU 擁有賣家、版本與事件 | Accepted | P0a / P2 | [ADR-0011-product-aggregate-boundary.md](ADR-0011-product-aggregate-boundary.md) |
| ADR-0012 | 資料存取採用 jOOQ，產生的程式碼進版控 | Accepted | P0 | [ADR-0012-jooq-data-access.md](ADR-0012-jooq-data-access.md) |
| ADR-0013 | 後台前端技術與瀏覽器端 Auth／CORS | Accepted | P0（並行開發） | [ADR-0013-admin-frontend-stack-and-browser-auth.md](ADR-0013-admin-frontend-stack-and-browser-auth.md) |
| ADR-0014 | 庫存流水帳不可修改，並兼作調帳的冪等紀錄 | Accepted | P0 / P2 | [ADR-0014-append-only-stock-ledger-as-adjustment-idempotency-record.md](ADR-0014-append-only-stock-ledger-as-adjustment-idempotency-record.md) |
| ADR-0015 | 購物車不鎖價不預留、下單扣減走事件、加入不做冪等 | Accepted | P0 / P2 | [ADR-0015-cart-without-holds-event-deduction-and-non-idempotent-add.md](ADR-0015-cart-without-holds-event-deduction-and-non-idempotent-add.md) |
| ADR-0016 | 結帳冪等與租約分表、付款單向依賴、每筆付款只裁決一次 | Accepted | P0 / P2 | [ADR-0016-checkout-lease-and-single-payment-decision.md](ADR-0016-checkout-lease-and-single-payment-decision.md) |
| ADR-0017 | 付款結果單一確認入口、退款先查再送、對帳只記錄與 Mock PSP 隔離 | Accepted | P0 / P1 | [ADR-0017-payment-single-confirmation-and-mock-psp-isolation.md](ADR-0017-payment-single-confirmation-and-mock-psp-isolation.md) |

## 撰寫與維護規範

1. **命名規則**：採用 `ADR-XXXX-<short-kebab-title>.md` 四位數遞增編號，檔名全小寫並以連字號分隔。
2. **語系與格式**：統一使用繁體中文與 LF 換行（檔尾保留單一換行符），不出現個人敏感資訊或本機絕對路徑。
3. **狀態流轉**：
   - `Planned`：已排入路線圖但尚未取得關鍵實測數據或完成設計收斂。
   - `Proposed`：草案階段，等待 Tech Lead 或相關團隊審查。
   - `Accepted`：已拍板並進入實作與 CI 驗證。
   - `Superseded`：已被新 ADR 取代（須於標頭註明取代者編號，不直接刪除歷史紀錄）。
   - `Deprecated`：因需求變更或架構退場而不再適用。
4. **標準結構**：每份正式 ADR 須包含以下固定章節：
   - Metadata 標頭（狀態、日期、對應版本／階段、相關文件）
   - 背景與問題（Context）
   - 決策（Decision）
   - 放棄的方案與取捨理由（Alternatives Considered & Rejected）
   - 影響與約束（Consequences & Guardrails）
   - 驗證方式與重新評估門檻（Verification & Revisit Triggers）
5. **與 SSOT 同步**：若實作或壓測結果改變既定架構邊界，須同步更新 [mercato.md](../mercato.md) 與對應 ADR（必要時以新 ADR 取代舊 ADR）。
