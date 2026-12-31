package io.github.joe830507.mercato.search.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.joe830507.mercato.catalog.api.SkuSnapshot;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import io.github.joe830507.mercato.search.api.InvalidSearchException;
import io.github.joe830507.mercato.search.api.ProductHit;
import io.github.joe830507.mercato.search.api.ProductPage;
import io.github.joe830507.mercato.search.api.ProductQuery;
import io.github.joe830507.mercato.search.api.ProductSort;
import io.github.joe830507.mercato.search.api.SearchUnavailableException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.QueryTimeoutException;

class BrandCategoryStockSearchTest extends SearchTestBase {

    @ParameterizedTest
    @CsvSource(textBlock = """
            AT&T,              att
            at&t,              att
            '  ＡＴ＆Ｔ  ',     att
            ATT,               plain
            Nova Audio,        nova
            'nova　 AUDIO',    nova
            Nova,              ''
            unknown,           ''
            '   ',             att nova none plain
            """)
    void brandMustMatchAsAWholeAndKeepsSymbols(String brand, String expected) {
        index(
                branded("att", "電話", "AT&T", List.of("cat"), sku("黑", 100)),
                branded("plain", "電話", "ATT", List.of("cat"), sku("黑", 100)),
                branded("nova", "耳機", "Nova Audio", List.of("cat"), sku("黑", 100)),
                product("none", "耳機", sku("黑", 100)));

        assertThat(ids(search.search(query(null, brand))))
                .containsExactlyInAnyOrder(expected.isEmpty() ? new String[0] : expected.split(" "));
    }

    @Test
    void brandCombinesWithOtherConditionsAndBindsTheCursor() {
        index(
                branded("a", "耳機", "Nova", List.of("cat"), sku("黑", 300)),
                branded("b", "耳機", "Nova", List.of("cat"), sku("黑", 100)),
                branded("c", "喇叭", "Nova", List.of("cat"), sku("黑", 200)),
                branded("d", "耳機", "Other", List.of("cat"), sku("黑", 100)));

        ProductPage first = search.search(
                new ProductQuery("耳機", "cat", "nova", null, null, ProductSort.PRICE_ASC, 1, null));
        ProductPage second = search.search(
                new ProductQuery("耳機", "cat", "NOVA", null, null, ProductSort.PRICE_ASC, 1, first.nextCursor()));

        assertThat(ids(first)).containsExactly("b");
        assertThat(ids(second)).containsExactly("a");
        assertThat(second.nextCursor()).isNull();
        assertThatThrownBy(() -> search.search(
                new ProductQuery("耳機", "cat", "Other", null, null, ProductSort.PRICE_ASC, 1, first.nextCursor())))
                .isInstanceOf(InvalidSearchException.class);
    }

    @Test
    void keywordsMatchBrandsAndTheNamesOfTheCategoryAndItsAncestors() {
        publish(categoryEvent("root", 1, "影音設備", false));
        publish(categoryEvent("leaf", 1, "耳機", false));
        index(
                branded("in_leaf", "Air 降噪款", "Nova", List.of("root", "leaf"), sku("黑色", 100)),
                branded("elsewhere", "Air 降噪款", "Orion", List.of("other"), sku("黑色", 100)));

        assertThat(find("nova")).containsExactly("in_leaf");
        assertThat(find("耳機")).containsExactly("in_leaf");
        assertThat(find("影音設備")).containsExactly("in_leaf");
        // Every term may be found somewhere else: category, ancestor, brand, title and SKU value.
        assertThat(find("耳機 影音 nova 降噪 黑色")).containsExactly("in_leaf");
        assertThat(find("耳機 orion")).isEmpty();
        assertThat(find("機")).containsExactly("in_leaf");
    }

    @Test
    void relevanceRanksTitleThenBrandAndCategoryThenSkuValues() {
        publish(categoryEvent("headphones", 1, "耳機", false));
        index(
                branded("by_sku", "組合包", "Nova", List.of("other"), sku("耳機", 100)),
                branded("by_category", "降噪款", "Nova", List.of("headphones"), sku("黑", 100)),
                branded("by_brand", "降噪款", "耳機大王", List.of("other"), sku("黑", 100)),
                branded("by_title", "藍牙耳機", "Nova", List.of("other"), sku("黑", 100)),
                branded("exact", "耳機", "Nova", List.of("other"), sku("黑", 100)));
        List<String> expected = List.of("exact", "by_title", "by_brand", "by_category", "by_sku");

        assertThat(find("耳機")).isEqualTo(expected);
        assertThat(findAll("耳機", null, null, null, ProductSort.RELEVANCE, 1)).isEqualTo(expected);
    }

    @Test
    void productEventsThatArriveBeforeTheirCategoryAreFoundOnceItArrives() {
        publish(event(branded("a", "降噪款", "Nova", List.of("late"), sku("黑", 100))));
        assertThat(ids(search.search(new ProductQuery(null, "late", null, null, null, null, 10, null))))
                .containsExactly("a");
        assertThat(find("喇叭")).isEmpty();

        publish(categoryEvent("late", 1, "喇叭", false));

        assertThat(find("喇叭")).containsExactly("a");
    }

    @Test
    void renamingACategoryChangesWhatItsProductsAreFoundBy() {
        index(branded("a", "降噪款", "Nova", List.of("c"), sku("黑", 100)));
        publish(categoryEvent("c", 1, "喇叭", false));
        publish(categoryEvent("c", 2, "耳機", false));

        assertThat(find("喇叭")).isEmpty();
        assertThat(find("耳機")).containsExactly("a");
    }

    /** Every order of creation, rename and deletion, each delivered twice: the deletion wins. */
    @ParameterizedTest
    @ValueSource(strings = {"123", "132", "213", "231", "312", "321"})
    void lateCategoryEventsNeverBringADeletedCategoryBack(String order) {
        index(branded("a", "降噪款", "Nova", List.of("c"), sku("黑", 100)));
        var events = List.of(
                categoryEvent("c", 1, "喇叭", false),
                categoryEvent("c", 2, "耳機", false),
                categoryEvent("c", 3, "耳機", true));

        (order + order).chars().forEach(version -> publish(events.get(version - '1')));

        assertThat(find("喇叭")).isEmpty();
        assertThat(find("耳機")).isEmpty();
        assertThat(categoryRow("c")).isEqualTo("3 耳機 true");
    }

    @Test
    void redeliveredCategoryEventIsAppliedOnce() {
        var created = categoryEvent("c", 1, "耳機", false);
        publish(created);
        JDBC.sql("TRUNCATE mercato_search.category_index").update();

        publish(created);

        assertThat(JDBC.sql("SELECT count(*) FROM mercato_search.category_index").query(Long.class).single()).isZero();
    }

    @Test
    void rebuildRepairsCategoriesWithoutRevivingOrDowngradingThem() {
        catalogCategories.add(category("same", 1, "正確"));
        catalogCategories.add(category("behind", 2, "新名"));
        catalogCategories.add(category("missing", 1, "補上"));
        publish(categoryEvent("same", 1, "錯誤", false));
        publish(categoryEvent("behind", 1, "舊名", false));
        publish(categoryEvent("leftover", 2, "多餘", false));
        publish(categoryEvent("gone", 3, "刪除", true));

        search.rebuildIndex();

        assertThat(categoryRow("same")).isEqualTo("1 正確 false");
        assertThat(categoryRow("behind")).isEqualTo("2 新名 false");
        assertThat(categoryRow("missing")).isEqualTo("1 補上 false");
        assertThat(categoryRow("leftover")).isEqualTo("2 多餘 true");
        assertThat(categoryRow("gone")).isEqualTo("3 刪除 true");

        // A rename that was still on its way when the category was deleted.
        publish(categoryEvent("leftover", 3, "改名", false));
        assertThat(categoryRow("leftover")).endsWith("true");
        publish(categoryEvent("leftover", 4, "改名", true));
        assertThat(categoryRow("leftover")).isEqualTo("4 改名 true");

        // The catalog was read before an event that is already applied: the newer row stays.
        publish(categoryEvent("behind", 3, "更新", false));
        search.rebuildIndex();
        assertThat(categoryRow("behind")).isEqualTo("3 更新 false");
    }

    @Test
    void hitsCarryBrandImageAndStockOfListedSkus() {
        SkuSnapshot empty = sku("黑", 100);
        SkuSnapshot full = sku("白", 200);
        SkuSnapshot delisted = sku("紅", 300, SkuStatus.INACTIVE);
        index(
                branded("some", "耳機", "Nova", List.of("cat"), empty, full),
                product("none", "耳機", delisted, sku("黑", 100)));
        stocked.add(full.skuId());
        stocked.add(delisted.skuId());

        assertThat(search.search(keyword("耳機")).items()).containsExactlyInAnyOrder(
                new ProductHit("some", "cat", "耳機", "Nova", "https://images.example.com/some.jpg",
                        100, 200, "TWD", true),
                new ProductHit("none", "cat", "耳機", null, null, 100, 100, "TWD", false));
    }

    @Test
    void failingStockQueryFailsTheSearchInsteadOfShowingProductsAsSoldOut() {
        index(product("a", "耳機", sku("黑", 100)));
        inventoryFailure = new QueryTimeoutException("boom");

        assertThatThrownBy(() -> search.search(keyword("耳機")))
                .isInstanceOf(SearchUnavailableException.class)
                .hasCause(inventoryFailure);
        // Without a product on the page there is nothing to ask about.
        assertThat(find("喇叭")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"\u0000", "a\u0000b", "\t", "耳機\n", "\u007f", "\u0085"})
    void controlCharactersAreRejected(String value) {
        for (ProductQuery query : List.of(
                query(value, null),
                query(null, value),
                new ProductQuery(null, value, null, null, null, null, 20, null))) {
            assertThatThrownBy(() -> search.search(query)).isInstanceOf(InvalidSearchException.class);
        }
    }

    @Test
    void lengthsAreCountedInCharactersNotUtf16Units() {
        String longest = "😀".repeat(100);

        search.search(query(longest, longest));

        assertThatThrownBy(() -> search.search(query(null, longest + "a")))
                .isInstanceOf(InvalidSearchException.class);
        assertThatThrownBy(() -> search.search(query(longest + "a", null)))
                .isInstanceOf(InvalidSearchException.class);
    }

    private static ProductQuery query(String keyword, String brand) {
        return new ProductQuery(keyword, null, brand, null, null, null, 100, null);
    }

    private static io.github.joe830507.mercato.catalog.api.Category category(String id, long version, String name) {
        return new io.github.joe830507.mercato.catalog.api.Category(id, null, name, List.of(id), version);
    }

    private static String categoryRow(String id) {
        return JDBC.sql("SELECT version || ' ' || name || ' ' || deleted FROM mercato_search.category_index"
                        + " WHERE category_id = ?")
                .param(id).query(String.class).single();
    }
}
