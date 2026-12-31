package io.github.joe830507.mercato.search.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuSnapshot;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import io.github.joe830507.mercato.search.api.InvalidSearchException;
import io.github.joe830507.mercato.search.api.ProductHit;
import io.github.joe830507.mercato.search.api.ProductPage;
import io.github.joe830507.mercato.search.api.ProductQuery;
import io.github.joe830507.mercato.search.api.ProductSort;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class ProductSearchTest extends SearchTestBase {

    @ParameterizedTest
    @CsvSource(textBlock = """
            耳機,             earphones headset
            藍牙耳機,         earphones
            '  耳機  ',       earphones headset
            機,               earphones headset phone
            鍋,               pot
            type-c 耳機,      earphones
            TYPE,             earphones
            ｔｙｐｅ,         earphones
            x15,              phone
            X15手,            phone
            5g,               phone
            耳機 黑色,        headset
            黑色 256GB,       phone
            藍耳機,           ''
            耳機喇叭,         ''
            耳机,             ''
            耳機 鍋,          ''
            """)
    void findsKeywordsInTitlesAndSkuNames(String keyword, String expected) {
        index(
                product("earphones", "無線藍牙耳機 Type-C", sku("白色", 100)),
                product("headset", "電競耳機", sku("黑色", 100)),
                product("phone", "X15手機 5G", sku("黑色 / 256GB", 100)),
                product("pot", "琺瑯鑄鐵鍋", sku("20 公分", 100)));

        assertThat(find(keyword)).containsExactlyInAnyOrder(
                expected.isEmpty() ? new String[0] : expected.split(" "));
    }

    @Test
    void longerTermsMustAppearInARowAndNotAcrossFields() {
        // Has every pair of 無線耳機 (無線, 線耳, 耳機), but never the word itself.
        index(product("pairs", "無線 線耳 耳機", sku("無", 100)), product("fields", "無線", sku("耳機", 100)));

        assertThat(find("無線耳機")).isEmpty();
        assertThat(find("無線 耳機")).containsExactlyInAnyOrder("pairs", "fields");
    }

    @ParameterizedTest
    @ValueSource(strings = {"%", "_", "\\", "'", "😀", "%%%", "' OR 1=1 --", "{\"a\"}", "&|!()"})
    void specialCharactersAreNeverWildcardsOrErrors(String keyword) {
        index(product("a", "耳機", sku("黑", 100)));

        assertThat(find(keyword)).isEmpty();
        assertThat(find("耳機" + keyword.replaceAll("[a-zA-Z0-9]", ""))).containsExactly("a");
    }

    @Test
    void ordersByRelevanceFirstByDefault() {
        index(
                listed("spec_needed", "藍牙組合包", 9, "耳機"),
                listed("title_newer", "耳機 支援藍牙", 8, "a"),
                listed("title_older", "藍牙 耳機 Pro", 7, "a"),
                listed("same_time_b", "新款藍牙耳機", 6, "a"),
                listed("same_time_a", "新款藍牙耳機", 6, "a"),
                listed("equal", "藍牙-耳機", 1, "a"));

        List<String> expected = List.of(
                "equal", "title_newer", "title_older", "same_time_a", "same_time_b", "spec_needed");
        assertThat(find("藍牙 耳機")).isEqualTo(expected);
        assertThat(findAll("藍牙 耳機", null, null, null, ProductSort.RELEVANCE, 1)).isEqualTo(expected);
    }

    private static ProductSnapshot listed(String id, String title, int second, String specName) {
        return product(id, 1, ProductStatus.ACTIVE, title, List.of("cat"), T0.plusSeconds(second), sku(specName, 100));
    }

    @Test
    void priceRangeIncludesItsBoundsAndNeedsOneSkuInside() {
        index(product("a", "a", sku("low", 1_000), sku("high", 5_000)), product("b", "b", sku("only", 3_000)));

        assertThat(range(1_000L, 1_000L)).containsExactly("a");
        assertThat(range(5_000L, 9_000L)).containsExactly("a");
        assertThat(range(1_100L, 4_900L)).containsExactly("b");
        assertThat(range(1_100L, 2_900L)).isEmpty();
        assertThat(range(5_000L, null)).containsExactly("a");
        assertThat(range(null, 999L)).isEmpty();
        assertThat(range(0L, Long.MAX_VALUE)).containsExactlyInAnyOrder("a", "b");
    }

    private List<String> range(Long min, Long max) {
        return findAll(null, null, min, max, ProductSort.PRICE_ASC, 10);
    }

    @Test
    void onlyListedSkusCount() {
        index(product("a", "a", sku("紅色", 100, SkuStatus.INACTIVE), sku("藍色", 500), sku("綠色", 900)));
        index(product("none", "b", sku("紅色", 100, SkuStatus.INACTIVE)));

        assertThat(search.search(keyword(null)).items())
                .containsExactly(new ProductHit("a", "cat", "a", null, null, 500, 900, "TWD", false));
        assertThat(find("紅色")).isEmpty();
        assertThat(range(100L, 100L)).isEmpty();
    }

    /** Every combination of conditions and orders against a straightforward in-memory implementation. */
    @Test
    void matchesAnIndependentImplementation() {
        Random random = new Random(5);
        String[] words = {"無線", "藍牙", "耳機", "喇叭", "Pro", "X15", "手機", "殼", "黑色"};
        List<List<String>> paths = List.of(
                List.of("c1"), List.of("c1", "c2"), List.of("c1", "c2", "c3"), List.of("c4"));
        List<ProductSnapshot> products = IntStream.range(0, 300).mapToObj(i -> {
            String title = pick(random, words) + pick(random, words) + " " + pick(random, words);
            SkuSnapshot[] skus = IntStream.range(0, random.nextInt(4))
                    .mapToObj(s -> sku(pick(random, words), 100L * (1 + random.nextInt(9)),
                            random.nextInt(4) == 0 ? SkuStatus.INACTIVE : SkuStatus.ACTIVE))
                    .toArray(SkuSnapshot[]::new);
            ProductStatus status = random.nextInt(5) == 0 ? ProductStatus.INACTIVE : ProductStatus.ACTIVE;
            // Few distinct times, so that ties are common.
            return product("prd_" + (1000 + i), 1, status, title, paths.get(random.nextInt(4)),
                    T0.plusSeconds(random.nextInt(5)), skus);
        }).toList();
        index(products.toArray(ProductSnapshot[]::new));

        int nonEmpty = 0;
        for (String keyword : Arrays.asList(null, "耳機", "藍牙耳機", "機", "pro", "耳機 黑色", "無線耳機 pro")) {
            for (String category : Arrays.asList(null, "c1", "c2", "c3", "c4", "unknown")) {
                for (Long min : Arrays.asList(null, 300L)) {
                    for (Long max : Arrays.asList(null, 400L)) {
                        for (ProductSort sort : ProductSort.values()) {
                            List<String> expected = expected(products, keyword, category, min, max, sort);
                            assertThat(findAll(keyword, category, min, max, sort, 7))
                                    .as("%s %s %s-%s %s", keyword, category, min, max, sort)
                                    .isEqualTo(expected);
                            nonEmpty += expected.isEmpty() ? 0 : 1;
                        }
                    }
                }
            }
        }
        assertThat(nonEmpty).isGreaterThan(300);
    }

    private static List<String> expected(
            List<ProductSnapshot> products, String keyword, String category, Long min, Long max, ProductSort sort) {
        String phrase = keyword == null ? "" : keyword.toLowerCase(Locale.ROOT);
        List<String> terms = keyword == null ? List.of() : List.of(phrase.split(" "));
        Comparator<ProductSnapshot> byId = Comparator.comparing(ProductSnapshot::productId);
        Comparator<ProductSnapshot> newest = Comparator.comparing(ProductSnapshot::listedAt).reversed();
        Comparator<ProductSnapshot> cheapest = Comparator.comparing(p -> prices(p).min().orElseThrow());
        Comparator<ProductSnapshot> relevant = Comparator.comparing(p -> {
            String title = p.title().toLowerCase(Locale.ROOT);
            return title.equals(phrase) ? 0 : terms.stream().allMatch(title::contains) ? 1 : 2;
        });
        return products.stream()
                .filter(p -> p.status() == ProductStatus.ACTIVE && prices(p).findAny().isPresent())
                .filter(p -> category == null || p.categoryPath().contains(category))
                .filter(p -> prices(p).anyMatch(x -> (min == null || x >= min) && (max == null || x <= max)))
                .filter(p -> terms.stream().allMatch(term -> texts(p).stream().anyMatch(t -> t.contains(term))))
                .sorted((switch (sort) {
                    case RELEVANCE -> relevant.thenComparing(newest);
                    case NEWEST -> newest;
                    case PRICE_ASC -> cheapest;
                    case PRICE_DESC -> cheapest.reversed();
                }).thenComparing(byId))
                .map(ProductSnapshot::productId)
                .toList();
    }

    private static LongStream prices(ProductSnapshot product) {
        return product.skus().stream()
                .filter(sku -> sku.status() == SkuStatus.ACTIVE)
                .mapToLong(SkuSnapshot::priceMinor);
    }

    private static List<String> texts(ProductSnapshot product) {
        List<String> texts = new ArrayList<>(List.of(product.title().toLowerCase(Locale.ROOT)));
        product.skus().stream()
                .filter(sku -> sku.status() == SkuStatus.ACTIVE)
                .forEach(sku -> texts.add(sku.specName().toLowerCase(Locale.ROOT)));
        return texts;
    }

    private static String pick(Random random, String[] words) {
        return words[random.nextInt(words.length)];
    }

    @ParameterizedTest
    @EnumSource(ProductSort.class)
    void pagesThroughHundredsOfTiesExactlyOnce(ProductSort sort) {
        List<String> all = IntStream.range(0, 500).mapToObj(i -> "prd_%03d".formatted(i)).toList();
        all.forEach(id -> index(product(id, "耳機", sku("a", 99_000))));

        assertThat(findAll("耳機", "cat", 99_000L, 99_000L, sort, 7)).isEqualTo(all);
        assertThat(findAll(null, null, null, null, sort, 100)).isEqualTo(all);
    }

    @Test
    void lastPageHasNoCursorEvenWhenFull() {
        index(product("a", "a", sku("a", 100)), product("b", "b", sku("a", 100)));

        assertThat(search.search(new ProductQuery(null, null, null, null, null, null, 2, null)).nextCursor()).isNull();
        assertThat(search.search(new ProductQuery(null, null, null, null, null, null, 1, null)).nextCursor()).isNotNull();
    }

    @Test
    void changesWhilePagingNeverRepeatAnUnchangedProduct() {
        for (int i = 0; i < 6; i++) {
            index(product("prd_" + i, "耳機", sku("a", 1_000 * (i + 1))));
        }
        ProductPage first = search.search(new ProductQuery("耳機", null, null, null, null, ProductSort.PRICE_ASC, 2, null));

        index(product("prd_new", "耳機", sku("a", 100)));
        index(product("prd_3", 2, ProductStatus.INACTIVE, "耳機", List.of("cat"), T0, sku("a", 4_000)));
        ProductPage second = search.search(
                new ProductQuery("耳機", null, null, null, null, ProductSort.PRICE_ASC, 100, first.nextCursor()));

        assertThat(ids(first)).containsExactly("prd_0", "prd_1");
        assertThat(ids(second)).containsExactly("prd_2", "prd_4", "prd_5");
    }

    @Test
    void cursorHandlesExtremePrices() {
        long largest = Long.MAX_VALUE / 100 * 100;
        index(product("a", "a", sku("a", largest)), product("b", "b", sku("a", largest)));

        assertThat(findAll(null, null, null, null, ProductSort.PRICE_DESC, 1)).containsExactly("a", "b");
    }

    @Test
    void invalidQueriesAreRejected() {
        index(product("a", "a", sku("a", 100)), product("b", "b", sku("a", 100)));
        String cursor = search.search(new ProductQuery(null, null, null, null, null, null, 1, null)).nextCursor();

        assertInvalid(new ProductQuery("a".repeat(101), null, null, null, null, null, 20, null));
        assertInvalid(new ProductQuery(null, "a b", null, null, null, null, 20, null));
        assertInvalid(new ProductQuery(null, null, null, -1L, null, null, 20, null));
        assertInvalid(new ProductQuery(null, null, null, null, -1L, null, 20, null));
        assertInvalid(new ProductQuery(null, null, null, 200L, 100L, null, 20, null));
        assertInvalid(new ProductQuery(null, null, null, null, null, null, 0, null));
        assertInvalid(new ProductQuery(null, null, null, null, null, null, 101, null));
        assertInvalid(new ProductQuery(null, null, null, null, null, null, 20, "not a cursor"));
        assertInvalid(new ProductQuery(null, null, null, null, null, null, 20, "AAAA"));
        assertInvalid(new ProductQuery(null, null, null, null, null, ProductSort.PRICE_ASC, 20, cursor));
        assertInvalid(new ProductQuery("a", null, null, null, null, null, 20, cursor));
    }

    @Test
    void anyChangeToACursorIsDetected() {
        index(product("prd_a", "a", sku("a", 100)), product("prd_b", "b", sku("a", 100)));
        ProductQuery first = new ProductQuery(null, null, null, null, null, null, 1, null);
        String cursor = search.search(first).nextCursor();

        for (int i = 0; i < cursor.length(); i++) {
            char changed = cursor.charAt(i) == 'A' ? 'B' : 'A';
            assertInvalid(new ProductQuery(null, null, null, null, null, null, 1, cursor.substring(0, i) + changed + cursor.substring(i + 1)));
        }
        assertInvalid(new ProductQuery(null, null, null, null, null, null, 1, cursor + "="));
    }

    private void assertInvalid(ProductQuery query) {
        assertThatThrownBy(() -> search.search(query)).as(query.toString()).isInstanceOf(InvalidSearchException.class);
    }

    @Test
    void neverSwitchesToAPlanThatIgnoresTheConditions() {
        try (HikariDataSource single = new HikariDataSource()) {
            single.setJdbcUrl(DATA_SOURCE.getJdbcUrl());
            single.setUsername(DATA_SOURCE.getUsername());
            single.setPassword(DATA_SOURCE.getPassword());
            single.setMaximumPoolSize(1);
            JdbcClient jdbc = JdbcClient.create(single);
            SearchService sameConnection = new SearchService(
                    new ProductIndexRepository(jdbc, DSL_CONTEXT), new CategoryIndexRepository(DSL_CONTEXT), null, null,
                    new JdbcTransactionManager(single));

            for (int i = 0; i < 20; i++) {
                sameConnection.search(keyword("耳機"));
            }

            List<Long> genericPlans = new TransactionTemplate(new JdbcTransactionManager(single)).execute(tx -> jdbc
                    .sql("SELECT generic_plans FROM pg_prepared_statements WHERE statement LIKE '%tokens%'")
                    .query(Long.class).list());
            assertThat(genericPlans).isNotEmpty().containsOnly(0L);
        }
    }
}
