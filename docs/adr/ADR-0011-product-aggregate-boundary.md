# ADR-0011：商品聚合邊界

- **狀態**：Accepted
- **日期**：2026-12-29
- **對應版本 / 階段**：`mercato` v1.5.1 / P0a（P2 啟用多賣家）
- **相關文件**：
  - [Catalog PRD & SRS](../catalog/prd-srs.md)（`CAT-FR-001`、`002`、`008`、`009`）
  - [商品目錄與搜尋設計](../design/catalog-search.md)（第二、三、四、七節）
  - [ADR-0001：Schema-per-Module 與邊界把關](ADR-0001-naming-schema-per-module-and-boundary-enforcement.md)
  - [ADR-0004：Transactional Outbox 與 Idempotent Inbox](ADR-0004-transactional-outbox-and-event-publisher-abstraction.md)

---

## 背景與問題（Context）

一個商品（SPU）有多個規格（SKU）。現有實作把 `seller_id` 放在 SKU，商品有 `version` 但寫入時不比對。PRD 要求：

1. 一個商品只屬於一個賣家，SKU 繼承。
2. 更新要能發現別人已經改過（樂觀鎖），PRD 原文是 SPU 與 SKU 各有版本。
3. 上架中的商品至少有一個可售 SKU；同商品的規格組合不可重複。
4. 搜尋等下游以事件同步，舊事件不可覆蓋新資料。

需要決定：哪些資料一起鎖、一起加版本、一起發事件，以及賣家放在哪裡。

---

## 決策（Decision）

1. **SPU 是聚合根**。SPU、全部 SKU 與圖片是一個整體，任何異動都先鎖 SPU 那一列。
2. **一個 SPU 一個版本號**。任何異動讓 `product.version` 加 1；SKU 的寫入也帶 SPU 的 `expectedVersion`。`sku.price_version` 只供結帳判斷變價，不用於樂觀鎖。
3. **一次異動一筆事件，內容是完整商品**，`aggregateVersion` 就是 `product.version`。
4. **賣家屬於 SPU**，建立後不可改。`sku.seller_id` 保留為副本，由複合外鍵 `(product_id, seller_id)` 保證與 SPU 相同，做法與 [ADR-0008](ADR-0008-identity-and-authorization-boundary.md) 的 realm 隔離一致。
5. **分類不屬於商品聚合**，有自己的版本與事件。

欄位、約束與鎖順序見[設計說明](../design/catalog-search.md#三資料模型)。複合外鍵、規格唯一與併發停售已在 PostgreSQL 16.15 實測。

---

## 放棄的方案與取捨理由（Alternatives Considered & Rejected）

| 放棄方案 | 放棄理由 |
| :--- | :--- |
| **賣家只放 SKU（現況）** | 同一商品可以混入兩個賣家，資料庫擋不住；商品層的權限檢查也不知道該問哪個賣家。 |
| **賣家只放 SPU，SKU 不留副本** | 沒有重複資料，但無法用唯一索引保證「同一賣家內貨號唯一」，因為索引不能跨表；讀 SKU 也都要多一次 JOIN。副本由外鍵保護，不會不一致。 |
| **SKU 有獨立版本號** | 兩人改不同 SKU 不會衝突。但「最後一個可售 SKU」、「規格不可重複」、「屬性名稱一致」都跨 SKU，仍然要鎖 SPU；前端得同時管理多個版本，事件也需要另一個可比較的總版本。 |
| **每個 SKU 各自是聚合、各自發事件** | 下游要自己把多筆事件拼成一個商品，還要處理只到一半的狀態。 |
| **只發差異事件** | 事件較小，但漏一筆就永遠錯，消費者必須依序處理且不能跳過；重建與修復也更複雜。 |
| **用 trigger 或 `SERIALIZABLE` 保證跨 SKU 規則** | trigger 仍要自己處理併發；`SERIALIZABLE` 要讓所有呼叫端都能重試。鎖一列最簡單。 |

---

## 影響與約束（Consequences & Guardrails）

### 正向影響

- 跨 SKU 的規則只需要一把鎖，容易推論，也容易測試。
- 下游只要比較一個數字就知道新舊；漏看或亂序都能自行恢復。
- `SkuSnapshot.sellerId` 不變，購物車、結帳與庫存不需改契約。

### 成本與約束

- **同時改同一商品的不同 SKU 會衝突**，後到的一方得到 `409 VERSION_CONFLICT`，要重新載入。商品編輯頻率低，可以接受。
- **事件大小隨 SKU 數量增加**：改一個價格也送出整個商品。填滿所有欄位約 0.65 至 0.78 MB，因此 SKU 上限 100、描述上限 10,000 字不可任意提高。
- **所有寫入都必須先鎖 SPU**；繞過這個入口直接改 SKU，就會破壞上架規則。
- 商品不能轉讓給另一個賣家，只能另建商品。

---

## 驗證方式與重新評估門檻（Verification & Revisit Triggers）

### 驗證方式

- 整合測試直接對資料庫寫入賣家不同的 SKU、重複的規格與貨號，全部必須失敗。
- 併發停售最後兩個可售 SKU、併發改價：至少剩一個可售 SKU，且沒有遺失的更新。
- 同一商品的事件以各種順序、重複送達，最後索引都等於最大版本。

### 重新評估門檻

- 需要一個商品由多個賣家共同販售（同商品不同報價）：賣家與價格應移到新的「報價」聚合。
- `VERSION_CONFLICT` 在正常編輯或批次匯入中頻繁發生：先考慮批次 API，再考慮拆分版本。
- 單一商品需要超過 100 個 SKU，或 P2 導入 Kafka 後事件接近單筆上限：考慮事件只帶 ID 與版本，由下游回讀。
- 價格需要高頻更新（動態定價）：把價格移出商品聚合。
