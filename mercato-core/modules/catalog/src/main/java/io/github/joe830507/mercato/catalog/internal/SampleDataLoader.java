package io.github.joe830507.mercato.catalog.internal;

import io.github.joe830507.mercato.catalog.api.CatalogException;
import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.NewCategory;
import io.github.joe830507.mercato.catalog.api.NewProduct;
import io.github.joe830507.mercato.catalog.api.NewSku;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import io.github.joe830507.mercato.libs.eventenvelope.Money;
import java.io.IOException;
import java.io.InputStream;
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
 * Off unless {@code mercato.sample-data.enabled=true}. Entries that already exist are left alone.
 */
@Component
@ConditionalOnProperty(name = "mercato.sample-data.enabled", havingValue = "true")
class SampleDataLoader implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SampleDataLoader.class);
    private static final String SELLER = "sel_self_operated";

    record SampleData(List<NewCategory> categories, List<SampleProduct> products) {
    }

    record SampleProduct(
            String productId, String categoryId, String title, String description,
            ProductStatus status, List<SampleSku> skus) {
    }

    record SampleSku(String skuId, String specName, long priceMinor, SkuStatus status) {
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
        int created = 0;
        for (NewCategory category : data.categories()) {
            created += createIfAbsent(() -> catalog.createCategory(category));
        }
        for (SampleProduct product : data.products()) {
            created += createIfAbsent(() -> create(product));
        }
        log.info("Sample catalog data loaded: created={}, total={}",
                created, data.categories().size() + data.products().size());
    }

    private void create(SampleProduct product) {
        catalog.createProduct(new NewProduct(
                product.productId(), product.categoryId(), product.title(), product.description(),
                product.skus().stream()
                        .map(sku -> new NewSku(sku.skuId(), SELLER, sku.specName(), Money.twd(sku.priceMinor())))
                        .toList()));
        product.skus().forEach(sku -> catalog.changeSkuStatus(sku.skuId(), sku.status()));
        if (product.status() != ProductStatus.DRAFT) {
            catalog.changeStatus(product.productId(), ProductStatus.ACTIVE);
        }
        if (product.status() == ProductStatus.INACTIVE) {
            catalog.changeStatus(product.productId(), ProductStatus.INACTIVE);
        }
    }

    private int createIfAbsent(Runnable creation) {
        try {
            transaction.executeWithoutResult(tx -> creation.run());
            return 1;
        } catch (CatalogException ex) {
            if (ex.reason() != CatalogException.Reason.DUPLICATE_ID) {
                throw ex;
            }
            return 0;
        }
    }
}
