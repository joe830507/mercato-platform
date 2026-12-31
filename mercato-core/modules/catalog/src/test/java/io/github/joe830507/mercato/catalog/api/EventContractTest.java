package io.github.joe830507.mercato.catalog.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/** What consumers may receive, events written before the new fields included. */
class EventContractTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void oldProductEventsGetDefaultsForTheNewFields() {
        ProductSnapshot product = JSON.readValue("""
                {"productId": "prd_1", "version": 3, "status": "ACTIVE", "categoryId": "cat_1",
                 "categoryPath": ["cat_1"], "title": "t", "description": "", "listedAt": "2026-01-01T00:00:00Z",
                 "skus": [{"skuId": "sku_1", "sellerId": "sel_1", "specName": "黑 / M", "status": "ACTIVE",
                           "priceMinor": 100, "currency": "TWD", "priceVersion": 1},
                          {"skuId": "sku_2", "sellerId": "sel_1", "specName": "", "status": "ACTIVE",
                           "priceMinor": 100, "currency": "TWD", "priceVersion": 1}]}
                """, ProductSnapshot.class);

        assertThat(product.sellerId()).isEqualTo("sel_1");
        assertThat(product.brand()).isNull();
        assertThat(product.images()).isEmpty();
        assertThat(product.skus()).extracting(SkuSnapshot::skuCode).containsExactly("sku_1", "sku_2");
        assertThat(product.skus()).extracting(SkuSnapshot::imageUrl).containsOnlyNulls();
        assertThat(product.skus()).extracting(SkuSnapshot::attributes)
                .containsExactly(List.of(new SkuAttribute("規格", "黑 / M")), List.of());
    }

    @Test
    void oldEventWithoutSkusHasNoSeller() {
        assertThat(product(ProductStatus.DRAFT, "t", null, List.of()).sellerId()).isNull();
    }

    @Test
    void onlyDraftAndArchivedProductsMayLackAListingTime() {
        assertThat(product(ProductStatus.ARCHIVED, "t", null, List.of()).listedSkus()).isEmpty();
        assertThatIllegalArgumentException().isThrownBy(() -> product(ProductStatus.ACTIVE, "t", null, List.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> product(ProductStatus.INACTIVE, "t", null, List.of()));
    }

    @Test
    void lengthsAreLimitedInCodePoints() {
        assertThat(sku("😀".repeat(512)).specName()).isNotEmpty();
        assertThatIllegalArgumentException().isThrownBy(() -> sku("x".repeat(513)));
        assertThat(product(ProductStatus.DRAFT, "😀".repeat(200), null, List.of()).title()).isNotEmpty();
        assertThatIllegalArgumentException().isThrownBy(
                () -> product(ProductStatus.DRAFT, "x".repeat(201), null, List.of()));
        assertThatIllegalArgumentException().isThrownBy(
                () -> product(ProductStatus.DRAFT, "t", "x".repeat(101), List.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> product(ProductStatus.DRAFT, "t", null,
                List.of(new ProductImage("x".repeat(2049), true))));
    }

    @Test
    void categoryEventSurvivesSerialization() {
        CategorySnapshot deleted = new CategorySnapshot("cat_2", "cat_1", "n", List.of("cat_1", "cat_2"), 4, true);

        assertThat(JSON.readValue(JSON.writeValueAsString(deleted), CategorySnapshot.class)).isEqualTo(deleted);
    }

    private static SkuSnapshot sku(String specName) {
        return new SkuSnapshot(
                "sku_1", "sel_1", specName, SkuStatus.ACTIVE, 100, "TWD", 1, null, null, null);
    }

    private static ProductSnapshot product(
            ProductStatus status, String title, String brand, List<ProductImage> images) {
        return new ProductSnapshot("prd_1", 1, status, "cat_1", List.of("cat_1"), title, "",
                (Instant) null, List.of(), null, brand, images);
    }
}
