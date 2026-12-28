package io.github.joe830507.mercato.search.internal;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The page size is 3; races with live changes are covered by the application's catalog search test. */
class IndexRebuildTest extends SearchTestBase {

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 3, 4, 6, 7})
    void rebuildsFromNothing(int count) {
        List<String> ids = IntStream.range(0, count).mapToObj(i -> "prd_" + i).toList();
        ids.forEach(id -> catalogProducts.put(id, product(id, "耳機", sku("a", 100))));

        assertThat(search.rebuildIndex()).isEqualTo(count);

        assertThat(find("耳機")).isEqualTo(ids);
    }

    @Test
    void repairsWrongMissingAndLeftoverEntries() {
        for (int i = 0; i < 7; i++) {
            catalogProducts.put("prd_" + i, product("prd_" + i, "正確", sku("a", 100)));
        }
        // Wrong content under the same version and even under a version the catalog never reached.
        index(product("prd_1", "錯誤", sku("a", 900)));
        index(product("prd_2", 99, ProductStatus.ACTIVE, "錯誤", List.of("cat"), T0, sku("a", 900)));
        // Products the catalog does not have: before, between and after the existing ones.
        for (String leftover : List.of("aaa", "prd_3x", "zzz")) {
            index(product(leftover, "錯誤", sku("a", 900)));
        }

        search.rebuildIndex();

        assertThat(find("錯誤")).isEmpty();
        assertThat(find("正確")).hasSize(7);
        ProductSnapshot next = product("prd_2", 2, ProductStatus.ACTIVE, "更新", List.of("cat"), T0, sku("a", 100));
        publish(event(next));
        assertThat(find("更新")).containsExactly("prd_2");
    }
}
