# ADR-0010：登入類事件如何進入審計

- **狀態**：Proposed
- **日期**：2026-12-29
- **對應版本 / 階段**：`mercato` v1.5.1 / P0
- **相關文件**：
  - [IAM PRD & SRS](../iam/prd-srs.md)（`IAM-FR-009`，`IAM-NFR-002`、`005`）
  - [IAM 設計說明](../design/iam.md)（第六節）
  - [ADR-0008：身分與授權邊界](ADR-0008-identity-and-authorization-boundary.md)
  - Keycloak 26.1.5：[使用者事件](https://www.keycloak.org/docs/26.1.5/server_admin/#auditing-user-events)、[管理事件](https://www.keycloak.org/docs/26.1.5/server_admin/#auditing-admin-events)、[事件查詢 API 原始碼](https://github.com/keycloak/keycloak/blob/26.1.5/services/src/main/java/org/keycloak/services/resources/admin/RealmAdminResource.java)

---

## 背景與問題（Context）

PRD 要求登入成功與失敗、鎖定、登出、改密碼、MFA 異動都要進審計。但依 [ADR-0008](ADR-0008-identity-and-authorization-boundary.md)，這些動作都在 Keycloak 完成，後端不會收到通知。Keycloak 預設也不保存事件。

---

## 決策（Decision）

**P0 由 `iam` 每 30 秒透過 Admin API 拉取兩個 realm 的使用者事件與管理事件，轉成 `audit_logs`。** 事件對應與丟棄的欄位見[設計說明第六節](../design/iam.md#登入類事件)。

### Keycloak 設定

- 開啟使用者事件，只保存我們會用到的類型，保存 7 天。
- 開啟管理事件，但不含內容（`adminEventsDetailsEnabled=false`），避免存入個資。

### 拉取方式（26.1 的限制）

已對 26.1.5 實測：事件**沒有 ID**，`dateFrom` 只接受日期（傳毫秒會回 `400`），結果固定由新到舊。因此：

1. **游標**：每個 realm 與事件種類各存一個 `last_event_at`。每次從最新往回翻頁，直到早於「游標減 5 分鐘」為止。重疊 5 分鐘是為了接住較晚寫入的事件。
2. **日期篩選**：`dateFrom` 取起點的前一天，避免 Keycloak 與我們的時區不同。
3. **翻頁安全**：由新到舊時，途中新增的事件只會讓舊資料往後移，造成重複而不是遺漏。
4. **去重**：以 realm、時間、類型、使用者、client、Session、IP、錯誤與 `details` 計算 SHA-256，存入 `source_event_key`，由唯一索引擋下重複。同一毫秒內所有欄位都相同的事件會被視為同一筆，可接受。
5. **當機安全**：每頁各自提交，整段處理完才推進游標。中途當機就重做，由去重鍵擋下重複。
6. **多實例**：以游標列的 `FOR UPDATE SKIP LOCKED` 加租約，同一時間只有一個實例拉取；HTTP 期間不持有鎖。

升級到 26.2 以後，事件有 ID，也能用毫秒篩選與指定排序，第 2、4 點可以簡化。建議實作前先升級。

### 發現漏拉

| 情況 | 偵測方式 |
| :--- | :--- |
| 拉取停擺 | 距離上次成功超過 10 分鐘就告警 |
| 停擺超過保存期 | 恢復時游標早於保存期限，一定有遺漏：寫入一筆 `AUDIT_EVENT_GAP` 審計記錄缺口時間，並以 Critical 告警 |
| 有人關閉事件保存或減少類型 | 每次拉取前讀取事件設定，與預期不符就告警 |
| 其他遺漏 | 每天重讀前一整天並比對；補到任何一筆就遞增 `mercato_iam_event_pull_gap_total` 並告警 |

---

## 放棄的方案與取捨理由（Alternatives Considered & Rejected）

| 方案 | 延遲 | 可靠性 | 維護成本 |
| :--- | :--- | :--- | :--- |
| **定期拉取（採用）** | 約 30 秒 | 中斷後可在保存期內補回 | 只有我們的程式與設定 |
| **自製 Event Listener SPI** | 接近即時 | 要自己處理送不出去時的保存與重送，否則會遺失；同步呼叫還會拖慢登入 | 另一個 Java 專案，隨 Keycloak 版本建置、部署與測試 |

其他放棄的方案：

- **解析 Keycloak 日誌**：預設只有錯誤事件會寫進日誌；格式不是穩定契約，日誌遺失也無法補。
- **前端登入後回報後端**：失敗的登入不會回報，內容也可以偽造。
- **直接讀 Keycloak 資料庫**：依賴它的內部結構，升級就可能壞掉，也破壞系統邊界。
- **只留在 Keycloak，不寫入我們的審計**：保存期有限、不受只能新增的保護，調查時要查兩個地方。

---

## 影響與約束（Consequences & Guardrails）

### 正向影響

- 不需要在 Keycloak 安裝自製程式，升級容易。
- 拉取端當機或暫停，恢復後會自動補回。

### 成本與約束

- **審計約有 30 秒延遲**，暴力破解告警也一樣。即時阻擋靠 Keycloak 鎖定與入口層限流，不靠審計。
- **不是交易保證**：Keycloak 停機、強制終止或事件被手動清除時仍可能遺失，只能偵測，無法完全避免。
- Keycloak 會保存 7 天的 IP 與使用者輸入的帳號，屬個資，不應為了方便而延長。
- `audit_logs` 需要區分事件時間與寫入時間。
- 不存在的帳號登入失敗只寫日誌與指標，見 [D12](../design/iam.md#十需求差異與待確認)。

---

## 驗證方式與重新評估門檻（Verification & Revisit Triggers）

### 驗證方式

- 以真實 Keycloak 容器觸發每種事件，確認審計各恰好一筆，且沒有 Email、帳號原文或 Token。
- 在翻頁途中新增事件、在推進游標前當機、兩個實例同時拉取，結果都沒有遺漏與重複。
- 停止拉取超過保存期後恢復，必須留下缺口紀錄並告警。

### 重新評估門檻

- 需要秒級反應，例如依登入風險即時要求 MFA（P1／P2）：改用 Event Listener SPI，拉取保留作為補漏。
- 單次拉取的事件量大到 30 秒內處理不完，或每日比對經常補到遺漏。
- 導入 Kafka（P2）後，可重新評估由 Keycloak 直接送出事件。
