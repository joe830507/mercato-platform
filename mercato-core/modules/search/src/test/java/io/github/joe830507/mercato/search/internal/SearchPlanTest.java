package io.github.joe830507.mercato.search.internal;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.search.api.ProductSort;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reads the execution plans of the real queries on a large index. The number of products defaults to
 * 50,000; run with {@code -Dmercato.search.plan-products=1000000} for the figures in the design note.
 */
class SearchPlanTest extends SearchTestBase {

    private static final int PRODUCTS = Integer.getInteger("mercato.search.plan-products", 50_000);
    private static final String KEYWORD_INDEX = "idx_product_index_tokens_category";

    private static final String[] ADJECTIVES = {
        "無線", "藍牙", "有線", "輕量", "防水", "專業", "迷你", "折疊", "智慧", "經典", "環保", "加厚", "可調", "復古"};
    private static final String[] NOUNS = {
        "喇叭", "鍵盤", "滑鼠", "螢幕", "手機殼", "充電器", "背包", "水壺", "檯燈", "椅子", "書桌", "外套", "球鞋",
        "帽子", "手錶", "枕頭", "毛巾", "餐盤", "刀具", "收納箱", "雨傘", "相機", "腳架", "風扇", "麥克風", "耳罩",
        "主機", "投影機", "吹風機", "咖啡機"};
    private static final String[] BRANDS = {
        "Acme", "Nova", "Orion", "Zenith", "Luma", "Vertex", "Pulse", "Terra", "Kite", "Moss"};

    @BeforeAll
    static void fillIndex() throws Exception {
        JDBC.sql("TRUNCATE mercato_search.product_index, mercato_search.category_index").update();
        SearchPlanTest filler = new SearchPlanTest();
        Random random = new Random(42);
        TransactionTemplate transaction = new TransactionTemplate(TRANSACTIONS);
        List<Callable<Void>> batches = new ArrayList<>();
        List<ProductSnapshot> batch = new ArrayList<>();
        for (int i = 0; i < PRODUCTS; i++) {
            // 耳機 is in 0.5% of the titles, 鍋 in 0.1%, each noun in about 3%.
            String noun = i % 200 == 0 ? "耳機" : i % 1000 == 1 ? "鑄鐵鍋" : NOUNS[random.nextInt(NOUNS.length)];
            String brand = BRANDS[random.nextInt(BRANDS.length)];
            String title = brand + " " + ADJECTIVES[random.nextInt(ADJECTIVES.length)]
                    + noun + " " + (char) ('A' + random.nextInt(26)) + (char) ('A' + random.nextInt(26))
                    + "-" + (100 + random.nextInt(9900));
            int root = random.nextInt(10);
            int child = random.nextInt(20);
            String id = "prd_%08d".formatted(random.nextInt(1_000) * 1_000_000 + i % 1_000_000);
            long price = 100L * (1 + random.nextInt(50_000));
            var listedAt = T0.plusSeconds(random.nextInt(30_000_000));
            // One brand in a hundred products is rare enough to be worth an index.
            batch.add(branded(id, title, i % 100 == 7 ? "Rare&Co" : brand,
                    List.of("c" + root, "c" + root + "_" + child), listedAt,
                    sku("黑色", price), sku("白色", price + 10_000), sku("限定款", price + 50_000)));
            if (batch.size() == 1_000 || i == PRODUCTS - 1) {
                ProductSnapshot[] products = batch.toArray(ProductSnapshot[]::new);
                batches.add(() -> {
                    transaction.executeWithoutResult(tx -> filler.index(products));
                    return null;
                });
                batch.clear();
            }
        }
        try (ExecutorService executor = Executors.newFixedThreadPool(8)) {
            for (Future<Void> result : executor.invokeAll(batches)) {
                result.get();
            }
        }
        // A keyword that names a leaf category, and one that names a root with a tenth of all products.
        filler.categories.rewrite("c1_1", 1, "耳機");
        filler.categories.rewrite("c3", 1, "居家生活");
        JDBC.sql("VACUUM ANALYZE mercato_search.product_index").update();
    }

    @Override
    @BeforeEach
    void emptyIndex() {
        // Shared by all tests of this class.
    }

    @ParameterizedTest
    @ValueSource(strings = {"耳機", "鍋", "無線耳機", "zz-1234", "耳機 nova", "不存在", "龘"})
    void selectiveKeywordsUseTheIndexInEveryOrder(String keyword) {
        for (ProductSort sort : ProductSort.values()) {
            assertThat(explain(keyword, null, null, null, sort))
                    .contains(KEYWORD_INDEX)
                    .doesNotContain("Seq Scan");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"耳機", "耳機 nova", "耳機 不存在"})
    void keywordsThatNameACategoryUseTheSameIndex(String keyword) {
        for (ProductSort sort : ProductSort.values()) {
            assertThat(explain(keyword, null, null, null, sort))
                    .contains("category_path &&")
                    .contains(KEYWORD_INDEX)
                    .doesNotContain("Seq Scan");
        }
    }

    @Test
    void brandSearchesUseAnIndex() {
        String brandIndex = "idx_product_index_brand";
        assertThat(explain(null, null, "rare&co", null, null, ProductSort.NEWEST)).contains(brandIndex);
        for (ProductSort sort : ProductSort.values()) {
            assertThat(explain(null, null, "rare&co", null, null, sort)).doesNotContain("Seq Scan");
            assertThat(explain("耳機", null, "rare&co", null, null, sort)).doesNotContain("Seq Scan");
        }
    }

    @Test
    void otherSearchesAvoidReadingTheWholeTable() {
        for (ProductSort sort : ProductSort.values()) {
            assertThat(explain("耳機", "c1", 100_000L, 900_000L, sort)).contains(KEYWORD_INDEX);
            assertThat(explain(null, "c1_1", null, null, sort)).doesNotContain("Seq Scan");
            if (sort != ProductSort.RELEVANCE) {
                assertThat(explain(null, null, null, null, sort)).contains("Index Scan").doesNotContain("Seq Scan");
            }
        }
    }

    /** For the record only: when most products match, reading them in order can be the better plan. */
    @Test
    void printsPlansOfCommonKeywords() {
        for (ProductSort sort : ProductSort.values()) {
            explain("喇叭", null, null, null, sort);
            explain("黑色", null, null, null, sort);
            explain("居家生活", null, null, null, sort);
        }
    }

    private String explain(String keyword, String category, Long min, Long max, ProductSort sort) {
        return explain(keyword, category, null, min, max, sort);
    }

    private String explain(String keyword, String category, String brandKey, Long min, Long max, ProductSort sort) {
        String normalized = keyword == null ? "" : SearchText.normalize(keyword);
        ProductSort effective = normalized.isEmpty() && sort == ProductSort.RELEVANCE ? ProductSort.NEWEST : sort;
        ProductIndexRepository.Statement statement = ProductIndexRepository.searchStatement(
                new ProductIndexRepository.Criteria(normalized, categories.findByTerms(SearchText.terms(normalized)),
                        category, brandKey, min, max, effective, null, 21));
        List<String> plan = JDBC.sql("EXPLAIN (ANALYZE, BUFFERS) " + statement.sql())
                .params(statement.params())
                .query(String.class)
                .list();
        String text = String.join("\n", plan);
        System.out.printf("%n### keyword=%s category=%s brand=%s price=%s-%s sort=%s products=%d%n%s%n",
                keyword, category, brandKey, min, max, effective, PRODUCTS, text);
        return text;
    }
}
