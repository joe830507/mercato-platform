# jOOQ 試做結果

> 試做分支 `spike/jooq-poc`，不合併。環境：Java 25、Spring Boot 4.2.1、jOOQ 3.21.10、PostgreSQL 16.15。

## 結論

1. **相容性**：功能都能用，但**官方不支援「jOOQ 3.21 開源版＋PostgreSQL 16」**，開源版 3.21 的最低版本是 PostgreSQL 18。
2. **模組邊界**：守得住。故意違規時，三個測試都失敗。
3. **建置成本**：選 B（產生的程式碼進版控）。平常打包量不到增加，也不需要 Docker；CI 每個模組約多 3 秒。

**建議**：有條件採用，選 B。條件是先把 PostgreSQL 升到 18。若要留在 16，建議先不採用，繼續用 `JdbcClient`。

## 1. 相容性

| 項目 | 結果 |
| :-- | :-- |
| 版本 | 3.21.10，由 Spring Boot BOM 管理 |
| 授權 | 開源版是 Apache License 2.0（[LICENSE](https://github.com/jOOQ/jOOQ/blob/version-3.21.0/LICENSE)） |
| Java | 開源版 3.21 以 Java 21 為基準（[JDK 支援表](https://www.jooq.org/download/support-matrix-jdk)）。支援表的 Java 25 欄只列 3.22；3.21.10 在 Java 25 編譯與執行，本次測試全過 |
| PostgreSQL | 開源版最低版本：3.21 是 18、3.20 是 17、3.19 是 15（[資料庫支援表](https://www.jooq.org/download/support-matrix)）。舊版只有商業版支援 |
| PostgreSQL 16 實測 | 測試全過，但 jOOQ 記錄警告 `Database version is older than what dialect SQLDialect.POSTGRES supports: 16.15` |
| PostgreSQL 18 實測 | 只換映像檔，`Jooq*Test` 10 個測試全過、產生的類別相同、警告消失。其他模組與完整 `verify` 沒有在 18 跑過 |
| Jackson 2 | enforcer 通過；CI 的 `dependency:tree` 檢查 0 筆。enforcer 只檢查專案相依，**不檢查 Maven 外掛的相依**，所以 B 把 `jooq-codegen` 放在 test scope，而不是用外掛 |
| 交易 | `jooqAndJdbcClientRollBackAndCommitTogether`：同一個 `TransactionTemplate` 內兩邊互相看得到，一起回滾、一起提交 |
| 唯一約束 | `uniqueViolationBecomesDuplicateKeyExceptionWithTheConstraintName`：轉成 `DuplicateKeyException`，從 `PSQLException.getServerErrorMessage().getConstraint()` 取得名稱，可和產生的 `Keys.UQ_SKU_POSITION.getName()` 比對 |
| 鎖 | `forUpdateExcludesOthersAndForShareOnlyExcludesWriters`：`FOR UPDATE`、`FOR SHARE` 行為正確，`NOWAIT` 失敗會轉成 Spring 例外 |

留在 PostgreSQL 16 的風險：以後小版本若用了新語法，官方不保證修正。改用 3.19 可涵蓋 16，但會脫離 Boot BOM，**沒有試過**能否搭配 Boot 4.2.1。

## 2. 模組邊界

* 只讀 `mercato_catalog`，產生到 `catalog.internal.jooq`，不含 `flyway_schema_history`：11 個檔案、約 1,600 行。
* 在 `search` 暫時加入一個使用 `catalog.internal.jooq.Tables` 的類別，以下三個測試都失敗，之後已還原：
  * 既有的 `crossModuleAccessIsRestrictedToApiPackageOnly`
  * 既有的 `springModulithDiscoversAllDomainModulesAndVerifiesCleanly`
  * 新增的 `generatedJooqClassesAreOnlyUsedByTheirOwnModule`
* 每個模組的重複設定：`pom.xml` 兩個相依（10 行），加上一個 `JooqCodegenTest`（87 行）。各模組真正不同的只有模組名與列舉欄位。正式採用時應把共用部分移到 `libs/test-support`，估計每個模組剩 15 到 20 行（未實作）。

## 3. 建置成本

機器：Ryzen 7 7700（8 核 16 緒）、Windows 11、Docker Desktop（配 15 GB 記憶體）。先各暖機一次，再交錯跑 3 輪，取中位數。單位是秒。

| 指令 | 加入前 | A：每次產生 | B：進版控 |
| :-- | :-- | :-- | :-- |
| `./mvnw -B clean package -DskipTests` | 16.9（13.9–17.9） | 20.7（19.7–27.6），**+3.9** | 16.5（13.9–18.2），**−0.4，屬誤差** |
| `./mvnw -B -pl modules/catalog -am clean verify "-Dtest=CatalogServiceTest,JooqCodegenTest" -Dsurefire.failIfNoSpecifiedTests=false` | 16.7（13.6–16.9） | 22.7（19.6–23.3），**+6.0** | 20.0（17.5–20.5），**+3.3** |
| 7 個模組推算：平常打包 | — | 約 +27 | 約 0 |
| 7 個模組推算：含測試 | — | 約 +42 | 約 +23 |

* 推算是直接乘 7，沒有實測 7 個模組。各次之間誤差達數秒，請看量級，不要看小數。
* 完整 `verify` 各只跑一次，不能用來比較：加入前 3 分 12 秒、加入後（B，含 `clean` 與 `dependency:tree`）2 分 53 秒。
* A 用 `gmavenplus-plugin` 在 `generate-sources` 階段起容器、跑 Flyway、產生程式碼。做到可以量測，沒有放進分支。A 的缺點是連編譯都需要 Docker。
* B 的漂移檢查就是 `JooqCodegenTest`，`verify` 本來就會跑，CI 不必改。暫時加一個改欄位的 V3 後，測試確實失敗。

改了 migration 之後，重新產生：

```sh
./mvnw -pl modules/catalog -am test -Dtest=JooqCodegenTest -Dsurefire.failIfNoSpecifiedTests=false -Djooq.regenerate=true
```

## 4. 兩份查詢比較

結果相同：20 種篩選組合（`bothQueriesReturnTheSameForEveryCombinationOfFilters`，2 萬個商品）。執行計畫節點相同，都用到 `uq_sku_position`，有分類時也用到 `idx_product_category`（`plansMatchAndUseTheExpectedIndexes`）。不篩選時兩份都要全表掃描再排序，因為 V2 沒有 `(created_at DESC, product_id)` 索引，與 jOOQ 無關。

jOOQ（34 行）：

```java
List<AdminProductListItem> list(AdminProductListItem.Filter filter, int pageSize) {
    return listQuery(filter, pageSize).fetch(mapping(AdminProductListItem::new));
}
ResultQuery<Record8<String, String, ProductStatus, String, Instant, Integer, Long, Long>>
        listQuery(AdminProductListItem.Filter filter, int pageSize) {
    var where = noCondition();
    if (filter.status() != null) {
        where = where.and(PRODUCT.STATUS.eq(filter.status()));
    }
    if (filter.categoryId() != null) {
        where = where.and(PRODUCT.CATEGORY_ID.in(select(CATEGORY.CATEGORY_ID).from(CATEGORY)
                .where(CATEGORY.PATH.contains(new String[] {filter.categoryId()}))));
    }
    if (filter.after() != null) {
        where = where.and(PRODUCT.CREATED_AT.le(filter.after().createdAt()))
                .and(PRODUCT.CREATED_AT.lt(filter.after().createdAt())
                        .or(PRODUCT.PRODUCT_ID.gt(filter.after().productId())));
    }
    // Page first, so that SKUs are only aggregated for the rows returned.
    var p = PRODUCT.as("p");
    var page = dsl.selectFrom(PRODUCT).where(where)
            .orderBy(PRODUCT.CREATED_AT.desc(), PRODUCT.PRODUCT_ID.asc())
            .limit(pageSize + 1).asTable(p);
    var active = SKU.STATUS.eq(SkuStatus.ACTIVE);
    var skuCount = count().as("sku_count");
    var minPrice = min(SKU.PRICE_MINOR).filterWhere(active).as("min_price");
    var maxPrice = max(SKU.PRICE_MINOR).filterWhere(active).as("max_price");
    var s = lateral(select(skuCount, minPrice, maxPrice).from(SKU).where(SKU.PRODUCT_ID.eq(p.PRODUCT_ID)))
            .as("s");
    return dsl.select(p.PRODUCT_ID, p.TITLE, p.STATUS, p.CATEGORY_ID, p.CREATED_AT,
                    s.field(skuCount), s.field(minPrice), s.field(maxPrice))
            .from(page).crossJoin(s)
            .orderBy(p.CREATED_AT.desc(), p.PRODUCT_ID.asc());
}
```

`JdbcClient`（38 行）：

```java
List<AdminProductListItem> list(AdminProductListItem.Filter filter, int pageSize) {
    Map<String, Object> params = new HashMap<>();
    return jdbc.sql(listSql(filter, pageSize, params)).params(params)
            .query((rs, row) -> new AdminProductListItem(
                    rs.getString("product_id"), rs.getString("title"),
                    ProductStatus.valueOf(rs.getString("status")), rs.getString("category_id"),
                    rs.getObject("created_at", OffsetDateTime.class).toInstant(), rs.getInt("sku_count"),
                    rs.getObject("min_price", Long.class), rs.getObject("max_price", Long.class)))
            .list();
}
String listSql(AdminProductListItem.Filter filter, int pageSize, Map<String, Object> params) {
    List<String> where = new ArrayList<>(List.of("TRUE"));
    if (filter.status() != null) {
        where.add("status = :status");
        params.put("status", filter.status().name());
    }
    if (filter.categoryId() != null) {
        where.add("category_id IN (SELECT category_id FROM mercato_catalog.category WHERE path @> ARRAY[:category]::text[])");
        params.put("category", filter.categoryId());
    }
    if (filter.after() != null) {
        where.add("created_at <= :createdAt AND (created_at < :createdAt OR product_id > :productId)");
        params.put("createdAt", filter.after().createdAt().atOffset(ZoneOffset.UTC));
        params.put("productId", filter.after().productId());
    }
    params.put("limit", pageSize + 1);
    return """
            SELECT p.product_id, p.title, p.status, p.category_id, p.created_at, s.*
              FROM (SELECT * FROM mercato_catalog.product WHERE %s
                     ORDER BY created_at DESC, product_id LIMIT :limit) p
             CROSS JOIN LATERAL (
                   SELECT count(*) AS sku_count,
                          min(price_minor) FILTER (WHERE status = 'ACTIVE') AS min_price,
                          max(price_minor) FILTER (WHERE status = 'ACTIVE') AS max_price
                     FROM mercato_catalog.sku WHERE product_id = p.product_id) s
             ORDER BY p.created_at DESC, p.product_id
            """.formatted(String.join(" AND ", where));
}
```

行數差不多。`JdbcClient` 版的 SQL 較好讀，也能直接貼到 psql。jOOQ 版的 `LATERAL` 與子查詢較繞，但欄位名與型別由編譯器檢查，動態條件不必拼字串。試做時手寫版就漏了 `::text[]`，到執行時才報 `text[] @> character varying[]`，jOOQ 版沒有這個問題。

## 5. 型別與踩到的坑

* **`TEXT[]`**：對應 `String[]`，`contains` 產生 `@> cast(? as text[])`，能用 GIN 索引。
* **`JSONB`**：對應 `org.jooq.JSONB`，只是包著字串，要自己用 Jackson 轉換。`@>` 能用 GIN 索引。catalog 沒有 `JSONB`，所以是用測試內的臨時表驗證，沒有驗證程式碼產生。
* **`TIMESTAMPTZ` → `Instant`**：預設不是 `Instant`，要設 `forcedType`。微秒完整保留；奈秒會被 PostgreSQL 四捨五入，應用程式仍要先截斷到微秒。
* **`COLLATE "C"`**：產生的類別不含定序資訊，但 SQL 會沿用欄位定序，排序與分頁正確。
* **部分索引**：`WHERE visible` 能用到。
* 狀態欄位可以直接對應既有的 Java 列舉，但要逐欄設定。
* 自我參照外鍵（`category.parent_id`）會讓產生器警告名稱衝突，所以關掉了用不到的 implicit join path。
* 主程式要取約束名稱時，需要 `PSQLException`；`postgresql` 目前在 catalog 是 test scope，要改成 compile。

## 6. 採用時每個新模組要做的事

1. `pom.xml` 加 `spring-boot-starter-jooq` 與 test scope 的 `jooq-codegen`。
2. 加上該模組的 `JooqCodegenTest`，填模組名與列舉欄位。
3. 執行重新產生的指令，提交 `internal/jooq`。架構測試會自動涵蓋新模組。
