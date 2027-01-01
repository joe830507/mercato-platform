# ADR-0005：支付、逾時與取消競態仲裁及庫存單向收斂狀態機

- **狀態**：Accepted
- **日期**：2026-12-27（2026-12-31 依模組三設計修訂：名稱對照、期限欄位、依賴反轉、回補上限；2027-01-02 依模組五設計補註第 4、5 節）
- **對應版本 / 階段**：`mercato` v1.3 / P0a（批次一第 3 項、批次三第 8–9 項、批次四第 10 項）
- **相關文件**：
  - [mercato.md](../mercato.md)（第六、十、十一節）
  - [p0a-test-plan.md](../p0a-test-plan.md)（第三節不變量 I1–I7、第四節情境 5–13 與 A/B/C、第五節案例 R1/R2）
  - [ADR-0003：防超賣採 PostgreSQL 條件式原子更新與排序防死鎖](ADR-0003-postgresql-conditional-update-for-inventory.md)
  - [ADR-0004：Transactional Outbox、Idempotent Inbox 與 EventPublisher 抽象](ADR-0004-transactional-outbox-and-event-publisher-abstraction.md)

---

## 背景與問題（Context）

電商交易最棘手的資安與帳務事故，往往不是單一功能寫錯，而是**非同步事件與併發競態**交錯所產生的邊界漏洞：

1. **付款成功撞上逾時釋放（情境 8）**：買家在付款期限最後一秒完成扣款，同時逾時排程正好將訂單標為 `EXPIRED` 並釋放庫存，若缺乏單一仲裁點，就會出現「訂單已付款卻沒有庫存」或「已釋放庫存卻未退款」的嚴重不一致。
2. **付款後秒取消與指令亂序（情境 A）**：買家付款成功後立刻按取消，若 `CancelRestock` 指令比 `Commit` 更早抵達 `inventory` 模組，傳統可逆狀態機會把剛回補的庫存又誤扣回去，或重複回補兩次造成庫存憑空增加。
3. **晚到付款與恢復途中當機（情境 7、C）**：金流 Webhook 延遲送達，或系統在寬限期內重新扣庫存後、更新訂單前當機，重啟時牆上時鐘已經超過寬限期；若以「當下重試時間」重新判斷寬限期，會導致系統誤發退款卻仍扣著剛保留的庫存。
4. **背景程序停擺與孤兒預留（情境 B）**：Outbox Relay 或背景排程停擺超過 45 分鐘後重啟，若孤兒預留掃描器單純依「預留建立超過 45 分鐘仍為 `HELD`」就直接釋放庫存，會把其實早已付款（只是 `Commit` 事件尚未送達）的訂單庫存誤放給別人買走。
5. **同結帳重複付款、刷卡被拒重試與退款持續失敗（情境 11、13、R1、R2）**：買家開啟多分頁付款、換卡重試是否延長期限、以及金流商退款端點長期故障時的降級處置，都必須有明確且可驗證的規則，才能守住不變量 I1–I7。

---

## 決策（Decision）

### 1. `Ordering` 作為唯一競態仲裁點（單一本地交易狀態 CAS ＋ 同交易寫 Outbox）

所有會改變訂單生命週期的事件——**付款確認、逾時掃描、買家／賣家取消、賣家出貨**——一律收斂到 `ordering` 模組的訂單紀錄做**單一本地交易狀態 CAS（Compare-And-Swap）**，並嚴格對照 [mercato.md](../mercato.md) 第六節的合法狀態轉換表（表中未定義的轉換一律拒絕並留下審計紀錄）：

```sql
UPDATE mercato_ordering.orders
   SET status     = :nextStatus,
       version    = version + 1,
       updated_at = :now
 WHERE order_id = :orderId
   AND status   = :expectedStatus;
```

- 狀態 CAS 成功後，在**同一個本地 ACID 交易內**寫入狀態歷程與對應的庫存 Outbox 指令（僅限三種標準指令：`Commit`（`mercato.inventory.commit_reservation`）、`Release`（`mercato.inventory.release_reservation`）、`CancelRestock`（`mercato.inventory.cancel_restock`））。
- 由於「決定勝負」與「發出庫存指令」在同一個資料庫交易內原子提交，徹底消滅跨模組中斷空窗（覆蓋情境 8、9、10）：
  - **取消撞出貨（情境 10）**：兩者競爭 `PREPARING` → `CANCELLING` / `SHIPPED` 的行級 CAS，必然只有一方成功。
  - **付款撞逾時（情境 8）**：兩者競爭 `PENDING_PAYMENT` → `PAID` / `EXPIRED`，結果唯一確定。

### 2. `mercato_inventory.reservation` 單向收斂狀態機、`CANCELLED_RESTOCKED` 吸收終態與顯式 `ReReserveAndCommit` 恢復轉換

為天然抵抗網路亂序與重複投遞（情境 A），`mercato_inventory.reservation`（邏輯表名）設計為以 **`CANCELLED_RESTOCKED` 為不可逆吸收終態**的單向收斂狀態機；唯一的受控例外是晚到付款寬限期恢復所使用的顯式冪等指令 **`ReReserveAndCommit(checkout_id)`**（對齊 `mercato.md` v1.3）：

```
                   ┌─── Commit / ReReserveAndCommit ───► COMMITTED ────┐
                   │                                         ▲         │
                   │                        ReReserveAndCommit (條件扣庫)
HELD ──────────────┼─── Release ───────────────────────► RELEASED      ├─── CancelRestock ──► CANCELLED_RESTOCKED (吸收終態)
                   └─── CancelRestock ─────────────────────────────────┘
```

各指令在 `inventory` 模組的完整冪等轉換表如下：

| 收到指令 | 目前 `HELD` | 目前 `COMMITTED` | 目前 `RELEASED` | 目前 `CANCELLED_RESTOCKED`（吸收終態） |
| :--- | :--- | :--- | :--- | :--- |
| **`Commit`** | 轉 `COMMITTED`（`reserved_qty -= qty`，確認售出） | 冪等略過（No-Op） | 拒絕／異常告警（寬限期內恢復必須改走 `ReReserveAndCommit`） | **吸收略過**（No-Op，不改變庫存與狀態） |
| **`Release`** | 轉 `RELEASED`（`reserved_qty -= qty`、`available_qty += qty`） | **冪等略過（No-Op）**（已確認付款不可釋放） | 冪等略過（No-Op） | **吸收略過**（No-Op） |
| **`ReReserveAndCommit`** | **直接轉 `COMMITTED`**（`reserved_qty -= qty`；原 `Release` 尚未抵達，之後遲到的 `Release` 看到 `COMMITTED` 將自動成為 No-Op） | **視為已完成，直接回報成功**（冪等重試，例如情境 C 當機恢復，絕不重複扣庫存） | 執行條件式原子更新 `WHERE available_qty >= qty`：成功則轉 `COMMITTED`；庫存不足則維持 `RELEASED` 並回報缺貨（由 `Ordering` 觸發自動退款） | **拒絕**（買家或系統已進入不可逆取消，一律由 `Ordering` 退款） |
| **`CancelRestock`** | 轉 `CANCELLED_RESTOCKED`（`reserved_qty -= qty`、`available_qty += qty`） | 轉 `CANCELLED_RESTOCKED`（`available_qty += qty`） | 轉 `CANCELLED_RESTOCKED`（僅狀態轉移；庫存已釋放，**不重複加回**） | 冪等略過（**絕不重複回補**） |

- **天然抗亂序（情境 A）**：即使付款後秒取消導致 `CancelRestock` 先於 `Commit` 抵達，`HELD` 會直接轉入 `CANCELLED_RESTOCKED` 並回補庫存；隨後遲到的 `Commit` 碰到吸收終態直接安全忽略；反之若 `Commit` 先到再收到 `CancelRestock`，也會從 `COMMITTED` 轉入 `CANCELLED_RESTOCKED` 並回補一次。無論到達順序與重送次數，最終狀態與庫存量完全一致。
- **三種標準 Outbox 指令契約（無 `CancelRestockIfCommitted`）**：`mercato.inventory.commands.v1` 嚴格僅定義 3 個標準庫存指令——`mercato.inventory.commit_reservation`、`mercato.inventory.release_reservation` 與 `mercato.inventory.cancel_restock`，**不存在**獨立的 `CancelRestockIfCommitted` 指令或事件類型。對齊 `InventoryService.cancelRestock` 實作、[mercato.md](../mercato.md) 與 [ADR-0004](ADR-0004-transactional-outbox-and-event-publisher-abstraction.md)：**已付款訂單的取消與庫存扣減狀態不明之防禦性退款路徑**使用 `mercato.inventory.cancel_restock`（`HELD` 釋放預留並轉 `CANCELLED_RESTOCKED`、`COMMITTED` 回補 `available_qty` 並轉 `CANCELLED_RESTOCKED`、`RELEASED` 僅狀態轉移至 `CANCELLED_RESTOCKED` 且零重複加回、`CANCELLED_RESTOCKED` 冪等略過；若指令早於預留抵達而查無紀錄，則寫入空的 `CANCELLED_RESTOCKED` 墓碑紀錄並拒絕後續同一 `checkoutId` 的預留請求）；相對地，**未付款訂單的逾時或取消**則維持使用 `mercato.inventory.release_reservation`（對齊本文件第 4 節）。
- **消除 `RELEASED` 恢復語意矛盾**：一般 `Commit` 絕不反向操作 `RELEASED`，只有寬限期晚到付款路徑能顯式呼叫 `ReReserveAndCommit(checkout_id)`，並統一處理 `RELEASED`（重新條件扣庫）、`HELD`（直接收斂為 `COMMITTED` 且令遲到 `Release` 失效）、`COMMITTED`（當機重試冪等成功）與 `CANCELLED_RESTOCKED`（拒絕）四種狀態。

#### 名稱對照

資料庫、程式與事件都用左欄；其他文件的舊名稱一律對應到左欄，不另建新值。

| 本專案使用的名稱 | 其他名稱 |
| :--- | :--- |
| 預留狀態 `HELD` | PRD 的 `RESERVED` |
| 預留狀態 `CANCELLED_RESTOCKED` | PRD 的 `RESTOCKED` |
| 流水類型 `ADJUST` | PRD 的 `MANUAL_ADJUST` |
| 流水類型 `CANCEL_RESTOCK` | PRD 的 `RESTOCK` |
| 方法 `reacquire` | 本文件的 `ReReserveAndCommit` |

#### 轉換的寫法

- 每次轉換先以 `SELECT ... FOR UPDATE` 鎖定預留並讀出目前狀態，再以**明確的前置狀態**做條件更新（`WHERE checkout_id = :id AND status = :expected`），受影響列數不是 `1` 就視為程式錯誤並回滾。
- `CancelRestock` 不可限定只能從 `COMMITTED` 開始。取消與付款確認是兩個事件，取消可能先到；若只接受 `COMMITTED`，先到的取消會被略過，之後的 `Commit` 又把庫存扣走，這批庫存就再也不會回補。

#### 回補撞上總量上限

單一 SKU 的 `available_qty + reserved_qty` 上限為 1,000 萬（[ADR-0003](ADR-0003-postgresql-conditional-update-for-inventory.md)）。從 `COMMITTED` 回補會增加總量，可能超過上限。此時整筆指令回滾並以 `NonRetryableEventException` 轉 `FAILED`、觸發告警，**不可略過，也不可只回補一部分**。營運先調降庫存，再用既有的事件重送功能處理。

### 3. 孤兒預留掃描反查 `Ordering`（含 Fail-Safe 跳過，覆蓋情境 B）

當背景程序或 Outbox Relay 停擺超過 45 分鐘後重啟，孤兒預留掃描器（Orphan Reservation Sweeper）遵守嚴格防誤放規則：

1. **僅掃描仍為 `HELD`、建立超過 45 分鐘，且超過 `reservation.payment_deadline_at` 30 分鐘的預留紀錄**。
2. **釋放前必須反查 `Ordering` 該訂單的真實狀態**：
   - 訂單為 `PAID`、`PREPARING`、`SHIPPED`、`DELIVERED`、`COMPLETED` → **絕不釋放**，改為補送冪等 `Commit` 指令使其收斂。
   - 訂單為 `CANCELLING` 或 `CANCELLED` → 比照取消流程執行冪等 `CancelRestock`（而非單純 `Release`），確保終態收斂至 `CANCELLED_RESTOCKED`。
   - 訂單為 `EXPIRED` 或確認不存在（建單中途失敗遺留）→ 執行 `Release` 釋放庫存。
   - **查詢失敗（逾時、資料庫異常或網路錯誤）** → 採 **Fail-Safe 跳過**並記錄警告，交由下一輪重試，絕不在資訊不明時盲目釋放庫存。
   - 訂單仍為 `PENDING_PAYMENT` → 同樣**跳過並記錄警告**。這代表 `ordering` 的逾時工作停擺；勝負由 `ordering` 決定，`inventory` 不可搶先釋放。
3. **依賴反轉**：掃描由 `inventory` 執行，反查訂單的介面定義在 `inventory.api`，由 `ordering` 實作。`ordering` 會呼叫 `inventory.api`，所以 `inventory` 不可反過來依賴 `ordering.api`，否則形成模組循環。
4. **啟用條件**：`ordering` 尚未提供實作前，掃描預設關閉；設定為開啟卻找不到實作時，應用程式啟動失敗，不可默默當成「訂單不存在」。

#### `reservation.payment_deadline_at` 只用於監控

`reserve` 的呼叫端傳入付款期限，`inventory` 存在 `reservation.payment_deadline_at`。它只用來計算逾期未釋放的積壓，以及篩選孤兒掃描的對象。**`inventory` 不會因為期限到了就自行釋放**：逾時與付款的勝負只能在 `ordering` 的狀態 CAS 決定，兩邊各自計時會把已付款的庫存放掉。

### 4. `payment_deadline_at` 與不可變 `first_confirmed_at` 驅動寬限期與當機防呆（情境 5、7、8、C、R1、R2）

- **固定付款期限（`payment_deadline_at`）**：建單時寫入 `created_at + 15 分鐘`，**之後永不變更**。
  - 刷卡明確被拒（案例 R1）：維持 `PENDING_PAYMENT` 與 `HELD`，買家可在原期限內換卡重試；遲到的舊卡失敗通知不倒退狀態。
  - 重試不延長期限（案例 R2）：超過 `payment_deadline_at` 的新付款請求直接拒絕，不向金流商發起扣款。
  - 金流結果不明（情境 5）：期限內維持 `PENDING_PAYMENT` 並主動查單，單次逾時不可判失敗；到期仍不明則照常轉 `EXPIRED` 釋放庫存並持續查單，若後續查出成功則進入下方晚到付款規則。
- **不可變首次確認時間（`first_confirmed_at`）**：由我方系統在首次確認付款成功當下以注入的 `Clock` 寫入並永久鎖定——**不使用金流商回傳的時間（防時鐘偏移），也不使用後續重試當下的時間**。
- **30 分鐘寬限期判定矩陣**（以 `first_confirmed_at` 對照 `payment_deadline_at`）：
  1. `first_confirmed_at <= payment_deadline_at + 30m` 且訂單仍為 `PENDING_PAYMENT`：直接沿用原預留，CAS 轉 `PAID` 並送出 `Commit`。
  2. `first_confirmed_at <= payment_deadline_at + 30m` 且訂單已為 `EXPIRED`（包含期限內付款但逾時排程搶先跑完）：向 `inventory` 呼叫顯式冪等指令 **`ReReserveAndCommit(checkout_id)`**——若原預留為 `RELEASED` 則以條件式原子更新重新扣庫轉 `COMMITTED`；若原 `Release` 尚未到達（仍為 `HELD`）則直接轉 `COMMITTED`（令遲到 `Release` 成為 No-Op）；若為 `COMMITTED`（當機重試）直接回報成功。成功後 `Ordering` 將訂單 CAS 轉 `PAID`；若庫存不足回報缺貨，則維持 `EXPIRED` 並自動觸發退款。
  3. `first_confirmed_at > payment_deadline_at + 30m`：一律觸發自動退款，不轉 `PAID`；若訂單仍為 `PENDING_PAYMENT` 則同時轉 `EXPIRED` 並送出 `Release`。
  4. 訂單為 `CANCELLING` 或 `CANCELLED`（買家已取消）：不論時間早晚，一律觸發自動退款。
- **2027-01-02 補註（[ADR-0016](ADR-0016-checkout-lease-and-single-payment-decision.md)）**：P0 單體內，第 2 點的 `ReReserveAndCommit` 加入與訂單狀態相同的交易，一起提交或一起回滾，所以下方「重新保留後、改訂單前」不會留下中間狀態，中斷後重送同一事件即可。P2 拆服務後才分成兩段，屆時依下方規則冪等收斂。退款一律經 `mercato.payment.commands.v1` 通知 `payment`。
- **恢復途中當機防呆（情境 C）**：若系統在「寬限期內重新保留庫存成功後、更新訂單為 `PAID` 前」當機，重啟時牆上時鐘雖已超過寬限期，由於恢復流程依據不可變的 `first_confirmed_at` 判定，仍會沿著寬限期內路徑冪等完成 `PAID`（不重複扣庫、不誤退款）；而任何在異常路徑下需要觸發防禦性退款的流程，若不確定庫存是否已確認扣減，則統一發出冪等的 `CancelRestock`（`mercato.inventory.cancel_restock`）指令，確保不論預留處於 `HELD`、`COMMITTED` 或 `RELEASED` 皆安全收斂至 `CANCELLED_RESTOCKED`，不會出現「退了款卻仍扣著庫存」或重複回補的資損。

### 5. `checkout_sessions.settled_payment_id` 防雙重付款（情境 13）

每次結帳（`checkout_sessions`）維護可為空的唯一鎖定欄位 `settled_payment_id`：

- 首次收到有效成功付款時，以條件式原子更新鎖定：
  ```sql
  UPDATE mercato_ordering.checkout_sessions
     SET settled_payment_id = :paymentId,
         updated_at         = :now
   WHERE checkout_id = :checkoutId
     AND settled_payment_id IS NULL;
  ```
- 若受影響列數為 `1`，該筆付款成為本次結帳唯一有效付款；若為 `0`，再比對現有 `settled_payment_id`：
  - 與當前 `paymentId` 相同 → 屬於重複通知（情境 6），冪等略過。
  - 與當前 `paymentId` 不同 → 屬於同結帳重複付款（情境 13），立即為多付的該筆 `paymentId` 建立自動退款，原訂單不受影響。

**2027-01-02 補註（[ADR-0016](ADR-0016-checkout-lease-and-single-payment-decision.md)）**：「有效成功付款」指真的讓訂單轉為 `PAID` 的付款，上述更新與訂單轉 `PAID` 在同一交易。因過晚、缺貨或已取消而退款的付款**不寫入** `settled_payment_id`，寬限期內的另一筆付款仍可成立。同一 `paymentId` 可能由不同事件各通知一次，因此每筆付款的裁決另存於 `payment_decisions`，只裁決一次；是否為重複通知以它判斷，不只比對 `settled_payment_id`。

### 6. 獨立退款狀態機與人工介入降級（情境 11）

- 退款擁有獨立生命週期（`PENDING` → `PROCESSING` → `SUCCEEDED` / `MANUAL_REVIEW`），與訂單取消解耦。
- 訂單進入 `CANCELLING` 時即一次性寫出 `CancelRestock` 回補庫存（不可逆），並建立退款任務；退款採用冪等鍵向金流商發起（防回應逾時但實際已成功造成重複退款）。
- 退款失敗時訂單維持 `CANCELLING`，系統執行**首次呼叫加上最多 5 次自動重試**（可設定）；仍失敗則轉為 `MANUAL_REVIEW` 並觸發高優先級告警，待人工對帳處理完成後才將訂單推進至 `CANCELLED`。

---

## 放棄的方案與取捨理由（Alternatives Considered & Rejected）

| 放棄方案 | 放棄理由 |
| :--- | :--- |
| **Saga Orchestrator 直接用同步 RPC 依序呼叫 `inventory` 與 `ordering`（不用 Outbox）** | 跨模組同步呼叫存在無法避免的中斷空窗：在 `inventory` 提交後、`ordering` 提交前當機，就會直接遺失狀態同步；引入分散式 2PC/XA 又會大幅犧牲可用性與鎖持有時間。 |
| **可逆式庫存預留狀態機（允許狀態自由來回轉換）** | 一旦指令因網路或重試亂序到達（例如 `CancelRestock` 先於 `Commit`），可逆狀態機無法區分「新的確認」還是「遲到的舊確認」，極易造成庫存被二次扣減或重複回補。 |
| **`inventory` 自行在 15 分鐘到期時釋放，或孤兒預留不反查 `Ordering` 就依時間釋放** | 當背景程序停擺超過 TTL（情境 B）時，系統會把已付款但尚未收到 `Commit` 的預留當成孤兒釋放，直接製造超賣事故。 |
| **依「金流商回傳時間」或「當下重試時間」判斷 30 分鐘寬限期** | 金流商伺服器時鐘可能偏移或延遲批次結算；若依重試當下時間判斷，則在恢復途中當機跨過邊界（情境 C）時會反覆改變決策結果，破壞冪等收斂。 |
| **付款明確失敗（刷卡被拒）時立刻取消訂單並釋放庫存** | 買家僅是卡片餘額不足或輸入錯誤，直接釋放庫存會導致極差購物體驗且迫使重新下單；維持 `PENDING_PAYMENT` 讓買家在原 15 分鐘期限內換卡重試（不延長期限），兼顧體驗與公平性。 |

---

## 影響與約束（Consequences & Guardrails）

### 正向影響

- 涵蓋 P0a 全部最複雜的 16 個失敗情境（特別是情境 5–13、A、B、C）與 2 個付款重試案例（R1、R2），嚴格守住不變量 I1–I7。
- 庫存狀態機具備數學上的交換律與冪等性，大幅簡化跨模組重試與災後復原邏輯。
- 退款與取消解耦，金流商短暫故障不會卡死庫存回補，長期故障也有明確的人工介入邊界。

### 成本與約束

- **訂單狀態不可隨意繞過 CAS**：所有對 `orders.status` 的更新都必須經過統一的狀態機服務與合法轉換表，禁止任何後門 SQL 直接改寫狀態。
- **跨模組查詢依賴**：孤兒預留掃描透過 `inventory.api` 定義、`ordering` 實作的介面反查訂單狀態（P2 拆服務後改為 HTTP/gRPC 查詢的實作），且必須嚴格實作 Fail-Safe 跳過語意。
- **退款人工處理運維**：進入 `MANUAL_REVIEW` 的退款需要搭配對帳排程（情境 12）與後台操作介面（P0a 第 11 項）完成閉環。

---

## 驗證方式與重新評估門檻（Verification & Revisit Triggers）

### 驗證方式

依據 [p0a-test-plan.md](../p0a-test-plan.md) 在 CI 自動化執行並要求**連續 20 次全數通過**，每個案例結束皆檢查不變量 I1–I7：

- **Barrier 與隨機併發**：情境 8（付款撞逾時）與情境 10（取消撞出貨）以 Barrier 強制跑完兩種先後順序，再疊加 100 輪隨機併發。
- **中斷點與真實殺程序**：情境 9（處理中斷）與情境 C（恢復途中當機）在關鍵提交點注入中斷，並包含至少一個真實中止進程案例。
- **亂序與停擺演練**：情境 A 強制讓 `CancelRestock` 早於 `Commit` 到達並各重送一次；情境 B 關閉背景排程並推進可控時鐘 46 分鐘，覆蓋已付款、`CANCELLING`、`CANCELLED`、不存在與查詢失敗五種子情境，另驗證 `PENDING_PAYMENT` 只告警不釋放。
- **重試與邊界驗證**：情境 7 測試剛好期限、期限 + 30m、期限 + 30m + 1ms 三個精確時間點；案例 R1、R2 驗證換卡成功與重試不延長期限；情境 11 驗證首次 + 5 次失敗轉 `MANUAL_REVIEW`；情境 13 驗證同結帳雙重付款自動退款一次。

### 重新評估門檻

- **多賣家部分取消與部分退款（P2）**：當 P2 導入單一結帳對應多賣家多張訂單、以及單張訂單內的部分商品退貨退款時，`checkout_sessions` 與 `refunds` 需擴充為支援多筆累計退款金額上限校驗（不超過實收金額），並撰寫後續 ADR 紀錄演進。
- **寬限期長度調整**：目前 `15m 付款期限 + 30m 寬限期` 為通用電商基準值；若未來支援極短效期票券或高波動秒殺商品，可依商品類型將期限與寬限期改為可配置策略，但「不可變 `payment_deadline_at` 與 `first_confirmed_at`」的核心仲裁不變量維持不變。
