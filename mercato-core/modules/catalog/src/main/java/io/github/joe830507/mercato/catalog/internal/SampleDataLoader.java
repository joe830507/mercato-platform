package io.github.joe830507.mercato.catalog.internal;

import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.NewCategory;
import io.github.joe830507.mercato.catalog.api.NewProduct;
import io.github.joe830507.mercato.catalog.api.NewSku;
import io.github.joe830507.mercato.catalog.api.ProductImage;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuAttribute;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import io.github.joe830507.mercato.libs.eventenvelope.Money;
import java.io.IOException;
import java.io.InputStream;
import java.util.Comparator;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Loads demo products through the module API, so they reach the search index as ordinary events.
 * Off unless {@code mercato.sample-data.enabled=true}. Loads only into a catalog without categories,
 * all in one transaction: either everything or nothing is there.
 */
@Component
@ConditionalOnProperty(name = "mercato.sample-data.enabled", havingValue = "true")
class SampleDataLoader implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SampleDataLoader.class);
    private static final String SELLER = "sel_self_operated";

    record SampleData(List<NewCategory> categories, List<SampleProduct> products) {
    }

    record SampleProduct(
            String productId, String categoryId, String title, String description, String brand,
            List<ProductImage> images, ProductStatus status, List<SampleSku> skus) {
    }

    record SampleSku(
            String skuId, String skuCode, List<SkuAttribute> attributes, long priceMinor, SkuStatus status) {
    }

    private final CatalogModuleApi catalog;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transaction;

    SampleDataLoader(CatalogModuleApi catalog, ObjectMapper objectMapper, PlatformTransactionManager transactionManager) {
        this.catalog = catalog;
        this.objectMapper = objectMapper;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        SampleData data;
        try (InputStream json = new ClassPathResource("sample-data/catalog.json").getInputStream()) {
            data = objectMapper.readValue(json, SampleData.class);
        }
        transaction.executeWithoutResult(tx -> load(data));
    }

    private void load(SampleData data) {
        if (!catalog.listCategories().isEmpty()) {
            log.info("Sample catalog data skipped: there are categories already");
            return;
        }
        data.categories().forEach(catalog::createCategory);
        // In product ID order, as the transaction keeps every product locked.
        data.products().stream()
                .sorted(Comparator.comparing(SampleProduct::productId))
                .forEach(this::create);
        log.info("Sample catalog data loaded: categories={}, products={}",
                data.categories().size(), data.products().size());
    }

    private void create(SampleProduct product) {
        long version = catalog.createProduct(new NewProduct(
                product.productId(), SELLER, product.categoryId(), product.title(), product.description(),
                product.brand(), product.images(),
                product.skus().stream()
                        .map(sku -> new NewSku(sku.skuId(), sku.skuCode(), sku.attributes(), null, sku.status(),
                                Money.twd(sku.priceMinor())))
                        .toList()))
                .version();
        if (product.status() != ProductStatus.DRAFT) {
            version = catalog.changeStatus(product.productId(), version, ProductStatus.ACTIVE).version();
        }
        if (product.status() == ProductStatus.INACTIVE) {
            catalog.changeStatus(product.productId(), version, ProductStatus.INACTIVE);
        }
    }
}
