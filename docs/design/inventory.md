# 庫存模組設計說明

> **依據**：[`mercato.md`](../mercato.md) 第六、十、十一節與 [P0a 測試計畫](../p0a-test-plan.md)。兩者不一致時以 `mercato.md` 為準。
> **範圍**：`inventory` 模組與它接收的事件指令。還沒有 HTTP API；發送指令的 Ordering 屬第 7 項以後，目前由測試代替。

## 一、資料模型

Schema 為 `mercato_inventory`，migration 為 `V2__create_stock_and_reservations.sql`。

| 資料表 | 內容 |
| ----- | ----- |
| `stock` | 每個 SKU 一列：`seller_id`、`available_qty`、`reserved_qty`，兩個數量都有 `>= 0` 的 CHECK |
| `reservation` | 每個 `checkout_id` 一列，記錄狀態 |
| `reservation_line` | 預留明細：SKU、`seller_id`、數量 |
| `stock_movement` | 只新增的庫存流水，每筆記錄兩個數量的增減 |

* `seller_id` 放在明細而不是 `reservation`，因為 P2 一次結帳可能跨賣家。
* 已售出的數量不另存欄位，由 `COMMITTED` 的明細加總。
* 每個 SKU 的流水加總等於 `stock` 現值，可用來核對。
* 時間欄位都沒有預設值，一律由應用層的 `Clock` 傳入。

## 二、公開介面

其他模組只能使用 `inventory.api` 的 `InventoryModuleApi`。

| 方法 | 用途 |
| ----- | ----- |
| `reserve` | 結帳時預留全部商品，或完全不預留 |
| `commit` | 付款成功，預留轉為售出 |
| `release` | 未付款的訂單逾時或取消，釋放預留 |
| `cancelRestock` | 已付款的訂單取消，回補庫存 |
| `reacquire` | 寬限期內確認付款時，重新扣回已釋放的庫存 |
| `adjustStock` | 增減可售庫存，第一次調整會建立 SKU；以 `adjustmentId` 冪等 |
| `findStock`、`findReservationStatus` | 查詢，只供顯示或判斷流程，不能用來決定能否售出 |

缺貨、重複、衝突都以回傳值表示，不丟例外。`reserve` 缺貨時以 `unavailableSkuIds` 列出全部不足的 SKU（依 `sku_id` 排序，含沒有庫存紀錄的），其他結果為空清單。清單來自同一次預留嘗試的逐項檢查，只反映當下。`reacquire` 只回報缺貨，不列出 SKU。

## 三、防超賣與死鎖

* **條件式原子更新**：檢查與扣減在同一個 `UPDATE ... WHERE available_qty + :delta >= 0`。並行交易等到列鎖後，PostgreSQL 會用最新值重新檢查條件，所以不會超賣。沒有先讀後寫，也不依賴 Redis。
* **全有或全無**：任一項不足就回滾整次預留，連 `reservation` 都不留下，同一個 `checkout_id` 之後可以再試。
* **列出全部缺貨**：遇到缺貨後，仍以同樣的條件更新與鎖順序檢查其餘商品，最後整次回滾，列鎖隨之釋放。其他結帳若正好在等這些列，會在回滾後以原本的數量重新檢查，不會被誤判為缺貨。
* **避免死鎖**：鎖的順序固定為先 `reservation`，再依 `sku_id` 排序的 `stock`。所有多商品操作都用同一個排序，且在 Java 排序，不受資料庫 collation 影響。

## 四、預留狀態

「–」表示不改變庫存與狀態。

| 目前狀態 | `commit` | `release` | `cancelRestock` | `reacquire` |
| ----- | ----- | ----- | ----- | ----- |
| `HELD` | → `COMMITTED` | → `RELEASED` | → `CANCELLED_RESTOCKED` | → `COMMITTED` |
| `COMMITTED` | – | – | → `CANCELLED_RESTOCKED` | – |
| `RELEASED` | 拒絕 | – | → `CANCELLED_RESTOCKED`（庫存已釋放，不再回補） | 有貨 → `COMMITTED`；缺貨則不變 |
| `CANCELLED_RESTOCKED` | – | – | – | 拒絕 |
| 沒有預留 | `NOT_FOUND` | 建立 `RELEASED` 空紀錄 | 建立 `CANCELLED_RESTOCKED` 空紀錄 | `NOT_FOUND` |

* **`CancelRestock` 早於 `Commit`**：直接進入終態並回補，之後到達的 `Commit` 不動作。
* **`RELEASED` 收到 `Commit` 時拒絕**：庫存可能已賣給別人，不能默默扣回。訂單端的正確流程是先呼叫 `reacquire`。回傳 `REJECTED` 並寫 `WARN` 日誌，直接呼叫 API 的一方不可忽略；經由事件送達時見第六節。
* **`reacquire` 直接到 `COMMITTED`，不回到 `HELD`**：否則遲到的 `Release` 會把已付款的庫存放掉。`Release` 尚未到達、仍是 `HELD` 時，直接沿用原預留。
* **空紀錄**：`Release` 或 `CancelRestock` 比預留先到時留下紀錄，之後才到的 `reserve` 會得到 `CHECKOUT_CLOSED`，不會佔住庫存。

### 冪等

* `reserve` 以 `checkout_id` 為鍵：相同商品與數量（不論順序）回 `ALREADY_RESERVED`，內容不同回 `LINES_MISMATCH`。
* 其他指令依上表判斷，重複執行不再改變庫存。
* 流水表有 `(checkout_id, sku_id, movement_type)` 唯一鍵，作為最後一道防線。

## 五、交易邊界

* 呼叫端已有交易時，庫存操作在 savepoint 內執行，因此能與 Inbox 紀錄一起提交；沒有交易時自行開啟。
* 被拒絕的操作只回滾庫存部分，不會讓呼叫端的交易變成只能回滾。
* 列鎖會持有到外層交易結束。同一個交易只呼叫一次庫存指令，之後不可再等待外部系統，否則會拖慢熱門商品，也可能破壞鎖的順序。
* 目前使用 JDBC 交易管理員。若之後改用 `JpaTransactionManager`，須另外確認 savepoint 支援；`InventoryModuleWiringTest` 會在組裝後的應用程式檢查這一點。

## 六、事件指令

訂單端在更新訂單狀態的同一個交易，用 `OutboxWriter` 寫出指令，由 Relay 送到 `InventoryCommandConsumer`。`reserve` 與 `reacquire` 需要立即知道結果，仍直接呼叫 API。

### 契約（v1）

| 事件名稱 | 對應操作 |
| ----- | ----- |
| `mercato.inventory.commit_reservation` | `commit` |
| `mercato.inventory.release_reservation` | `release` |
| `mercato.inventory.cancel_restock` | `cancelRestock` |

* **Topic**：`mercato.inventory.commands.v1`，只有庫存訂閱，其他消費者失敗時不會擋住庫存指令。
* **`partitionKey` 與 `checkoutId`**：都是結帳編號，同一筆結帳的指令因此有序；`partitionKey` 不符視為格式錯誤。
* **`schemaVersion`**：`1`。
* **`data`**：`{"checkoutId": "chk_..."}`。
* **`idempotencyKey`**：每個指令唯一，由訂單端決定，例如 `{orderId}:v{aggregateVersion}:commit`。
* 名稱與型別定義在 `inventory.api` 的 `InventoryCommandType` 與 `InventoryCommand`。

### 處理方式

* 每個事件一個交易，Inbox 紀錄（consumer group 為 `inventory`）與庫存變更一起提交或一起回滾。消費端不吞例外。
* 同一事件重複投遞由 Inbox 擋下；不同事件的重複或亂序指令由第四節的狀態表處理。
* 訂閱在 Spring 建立 bean 時完成，早於 Relay 開始輪詢，啟動前就在等待的指令第一次投遞就會成功。

| 結果 | 處理 |
| ----- | ----- |
| `APPLIED`、`UNCHANGED` | 成功 |
| `REJECTED`、`NOT_FOUND` | 算處理完成，不重試；寫 `ERROR` 日誌並遞增 `mercato_inventory_command_rejected_total` |
| 內容無法解析、版本不支援、名稱不認得、`partitionKey` 不符 | 以 `NonRetryableEventException` 直接轉 `FAILED` 並告警 |
| 資料庫錯誤等其他例外 | 由 Relay 自動重試，用盡後轉 `FAILED` |

* **被拒絕的指令**代表訂單與庫存不一致，重送也不會改變結果，需要人工查明；要恢復庫存只能走 `reacquire`。因為算處理完成，同一筆結帳之後的指令（例如 `CancelRestock`）照常執行。
* 指標與日誌在交易提交前送出，所以提交前當機可能重複告警，但不會漏掉。
* 事件轉 `FAILED` 後，同一筆結帳的後續庫存指令會等待，修正後可人工重送。

## 七、測試

整合測試使用 Testcontainers 的真實 PostgreSQL。每個案例結束後檢查整個資料庫的不變量 I1、I2、I3 與流水加總。

| 驗收 | 測試 |
| ----- | ----- |
| 情境 1 | 1,000 個執行緒同時搶 1 件，連續 5 輪：1 筆成功、999 筆缺貨 |
| 情境 4 | 缺貨商品分別排在第一、中間、最後；相反順序併發 100 輪；另用鎖強制重現會死鎖的交錯順序 |
| 列出全部缺貨 | 5 個 SKU 的全部 31 種缺貨組合，含沒有庫存紀錄的；200 筆併發搶兩個最後一件，落敗者都列出兩項；被拒的結帳不會讓別人誤判缺貨；檢查同時補貨與釋放 |
| 情境 A（庫存） | `Commit`、`Release`、`CancelRestock` 各兩次的全部 90 種順序；`Commit` 與 `CancelRestock` 併發 100 輪 |
| 狀態表 | 4 種狀態乘 4 種指令，共 16 格 |
| 事件指令 | 經由真實的 Outbox、Relay 與 Inbox：重複、亂序、消費端提交前後中斷、發送端回滾；被拒絕的指令不擋後續指令，格式錯誤直接轉 `FAILED` |
| 事件併發 | 4 個 Relay 同時輪詢 40 筆結帳的指令，並持續注入中斷，最終庫存正確 |
| 啟動順序 | 組裝後的應用程式啟動前就有等待中的指令，第一次投遞即成功 |

情境 1 目前在服務層驗證，因為還沒有結帳 API。`409 OUT_OF_STOCK` 與沒有 5xx 要等第 7 項才能驗證。

## 八、延後項目

| 項目 | 等待 |
| ----- | ----- |
| 由訂單端發送指令 | 第 7 項以後的 Ordering |
| 孤兒預留清理（含列出過久的 `HELD` 與所需索引） | 第 7、9 項的訂單狀態查詢 |
| 庫存調整的後台 API、操作者與審計紀錄 | 第 4、11 項 |
| Redis 售罄短快取 | 結帳 API 與 P0b 壓測數據；它只是快取，不影響正確性 |
