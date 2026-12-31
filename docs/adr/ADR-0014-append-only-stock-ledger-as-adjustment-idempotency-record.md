# ADR-0014：庫存流水帳不可修改，並兼作調帳的冪等紀錄

- **狀態**：Accepted
- **日期**：2026-12-31
- **對應版本 / 階段**：`mercato` v1.5.1 / P0（P2 導入分區時重新評估）
- **相關文件**：
  - [庫存 PRD & SRS](../inventory/prd-srs.md)（`INV-FR-002`、`005`、`006`、`009`，`INV-NFR-003`）
  - [庫存模組設計](../design/inventory.md)（第二、四、十二節）
  - [ADR-0003：防超賣採 PostgreSQL 條件式原子更新與排序防死鎖](ADR-0003-postgresql-conditional-update-for-inventory.md)
  - [ADR-0005：支付、逾時與取消競態仲裁及庫存單向收斂狀態機](ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md)

---

## 背景與問題（Context）

庫存流水帳 `mercato_inventory.stock_movement` 已經存在，每次庫存變動都會在同一筆交易寫入。後台人工調帳上線前，要決定三件事：

1. 流水帳是稽核依據，目前只靠程式不去改它，資料庫沒有任何限制。
2. 調帳必須帶 `Idempotency-Key`，重送時要回第一次的結果。第一次的結果要存在哪裡？
3. 新 SKU 的庫存是 0／0。這一列由誰、在什麼時候建立？

---

## 決策（Decision）

### 1. 流水帳只能新增，由資料庫 trigger 強制

- 沿用 `mercato_iam.audit_logs` 的做法：一個 trigger function，加上兩個 trigger。
  - `BEFORE UPDATE OR DELETE ... FOR EACH ROW`
  - `BEFORE TRUNCATE ... FOR EACH STATEMENT`
- 兩者不能合併。PostgreSQL 不支援 row 層級的 `TRUNCATE` trigger，實測回 `0A000: TRUNCATE FOR EACH ROW triggers are not supported`。
- 每筆流水同時記錄異動前後數量，並以 CHECK 保證「前＋增減＝後」。
- **trigger 擋不住資料表擁有者與 superuser**，他們可以停用或刪除 trigger。目前應用程式與 Flyway 使用同一個資料庫帳號，這個帳號就是擁有者，所以 trigger 只防程式錯誤與誤操作，不防惡意的管理者。上線前要把執行帳號與 migration 帳號分開，並對執行帳號 `REVOKE UPDATE, DELETE, TRUNCATE`。

### 2. 流水帳就是調帳的冪等紀錄

- `Idempotency-Key` 存進既有的 `adjustment_id`，由既有唯一鍵 `uq_stock_movement_adjustment` 保證一把鍵最多生效一次，不另建冪等表。
- 重送時比對 `skuId`、`delta`、去除前後空白的 `reason`。三者相同就用原紀錄組出第一次的結果；任一不同回 `409`。
- 被拒絕的調帳（庫存不足、超過上限）整筆回滾，不留流水，因此可以用同一把鍵重試。拒絕的經過記在審計日誌。

### 3. 新 SKU 不預先建立庫存列

- 沒有庫存列就視為 0／0：公開查詢顯示無貨、預留回缺貨、後台查詢回 0。
- 第一次人工調帳才建立庫存列。調帳前先透過 `catalog.api` 確認 SKU 存在，並取得 `seller_id`；不接受用戶端傳入 `seller_id`。

---

## 放棄的方案與取捨理由（Alternatives Considered & Rejected）

| 放棄方案 | 放棄理由 |
| :--- | :--- |
| **只靠程式規範或 Code Review 不改流水帳** | 一句寫錯的 SQL 就能破壞稽核依據，而且事後看不出來。 |
| **現在就只用 `REVOKE`，不建 trigger** | 目前只有一個資料庫帳號，而且它是資料表擁有者，`REVOKE` 對擁有者沒有實際約束（可以自行再授權）。要先拆分帳號，屬於上線前的工作。兩者最後會並用。 |
| **另建 `idempotency_keys` 表保存回應** | 同一件事存兩份，要再處理兩邊不一致與過期清理。流水帳補上前後數量後，已經足以組出第一次的結果。 |
| **被拒絕的調帳也保存結果** | 庫存不足是暫時狀態。保存後，補貨完用同一把鍵重試仍會得到舊的拒絕。 |
| **用 Redis 保存冪等鍵** | 鍵會過期或遺失，之後的重送就會重複加減；也無法與庫存變更放在同一筆交易。 |
| **訂閱商品事件，在 SKU 建立時預先建列** | 要回填所有既有 SKU；事件送達前仍然沒有庫存列，所以「沒有列視為 0／0」的處理省不掉；還多一個消費者與失敗情境。得到的只是一列 0／0。 |
| **用觸發器在資料庫層自動計算前後數量** | 規則藏在資料庫裡，Java 端看不到也難測試。條件更新的 `RETURNING` 已經能取得異動後的數量。 |

---

## 影響與約束（Consequences & Guardrails）

### 正向影響

- 任何一筆庫存都能從流水帳逐筆推算，也能檢查每筆的「前」是否接得上前一筆的「後」。
- 調帳、流水與冪等紀錄是同一列，不可能只成功一半。
- 建立商品與庫存完全解耦，商品上線不依賴庫存模組。

### 成本與約束

- **寫錯也不能改**：更正調帳要再做一次反向調帳。`reason` 不可填個人資料，因為無法刪除。
- **冪等鍵永久有效**：流水帳不刪除，所以一把鍵永遠不能用在另一筆調帳。用戶端每次調帳都要產生新的 UUID。
- **測試與本機資料不能清空流水表**：要重來只能重建 schema 或容器。
- **流水帳欄位之後難以回填**：新增必填欄位的 migration 要先停用 trigger，或讓欄位可為空。
- **分區會破壞唯一鍵**：PostgreSQL 分區表的唯一鍵必須包含分區欄位。P2 依時間分區時，`adjustment_id` 就不再全域唯一，必須先把冪等鍵移到不分區的表，見[設計第十二節](../design/inventory.md#十二p2-演進)。

---

## 驗證方式與重新評估門檻（Verification & Revisit Triggers）

### 驗證方式

- 對流水表執行 `UPDATE`、`DELETE`、`TRUNCATE`、`TRUNCATE ... CASCADE`，全部必須失敗。
- 同一把鍵併發送出相同內容、不同 SKU、不同數量：只生效一次，其餘回第一次的結果或 `409`，沒有 `500`。
- 庫存不足被拒後，補貨再用同一把鍵重試，必須成功。
- migration 的回填、約束與 trigger 已於 2026-12-31 在 PostgreSQL 18.7 容器實測，結果見[設計 2.4](../design/inventory.md#24-實測結果)。

### 重新評估門檻

- 流水表接近需要歸檔的規模（建議以 5,000 萬筆為檢討點，屆時以實測查詢與備份時間決定）。
- 開放賣家自助調帳，冪等鍵需要改成依賣家隔離。
- 需要刪除流水中的個人資料。
