package io.github.joe830507.mercato.catalog.internal;

import io.github.joe830507.mercato.catalog.api.CatalogEvents;
import io.github.joe830507.mercato.catalog.api.CatalogException;
import io.github.joe830507.mercato.catalog.api.CatalogException.Reason;
import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.Category;
import io.github.joe830507.mercato.catalog.api.NewCategory;
import io.github.joe830507.mercato.catalog.api.NewProduct;
import io.github.joe830507.mercato.catalog.api.NewSku;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuOffer;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import io.github.joe830507.mercato.libs.eventenvelope.Money;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.github.joe830507.mercato.libs.observability.CorrelationId;
import io.github.joe830507.mercato.libs.outbox.OutboxWriter;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Every product change goes through {@link #change}: lock, modify, bump the version, write the event. */
@Service
class CatalogService implements CatalogModuleApi {

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final int MAX_CATEGORY_NAME = 100;
    private static final int MAX_NAME = 200;
    private static final int MAX_DESCRIPTION = 10_000;

    private final CatalogRepository repository;
    private final OutboxWriter outbox;
    private final UuidV7Generator eventIds;
    private final TransactionTemplate transaction;
    private final Clock clock;

    CatalogService(
            CatalogRepository repository,
            OutboxWriter outbox,
            UuidV7Generator eventIds,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.repository = repository;
        this.outbox = outbox;
        this.eventIds = eventIds;
        this.transaction = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    static boolean isId(String value) {
        return value != null && ID.matcher(value).matches();
    }

    @Override
    public Category createCategory(NewCategory category) {
        requireId(category.categoryId(), "categoryId");
        requireText(category.name(), MAX_CATEGORY_NAME, "name");
        return transaction.execute(tx -> {
            List<String> path = new ArrayList<>();
            if (category.parentId() != null) {
                path.addAll(requireCategory(category.parentId()).path());
            }
            path.add(category.categoryId());
            if (!repository.insertCategory(category, path, now())) {
                throw duplicate(category.categoryId());
            }
            return new Category(category.categoryId(), category.parentId(), category.name(), List.copyOf(path));
        });
    }

    @Override
    public List<Category> listCategories() {
        return repository.listCategories();
    }

    @Override
    public ProductSnapshot createProduct(NewProduct product) {
        requireId(product.productId(), "productId");
        requireDetails(product.title(), product.description());
        product.skus().forEach(CatalogService::requireValid);
        return transaction.execute(tx -> {
            requireCategory(product.categoryId());
            OffsetDateTime now = now();
            if (!repository.insertProduct(product, now)) {
                throw duplicate(product.productId());
            }
            for (NewSku sku : product.skus()) {
                insertSku(product.productId(), sku, now);
            }
            return writeEvent(product.productId(), now);
        });
    }

    @Override
    public ProductSnapshot updateProduct(String productId, String categoryId, String title, String description) {
        requireDetails(title, description);
        return change(productId, now -> {
            requireCategory(categoryId);
            return repository.updateDetails(productId, categoryId, title, description);
        });
    }

    @Override
    public ProductSnapshot addSku(String productId, NewSku sku) {
        requireValid(sku);
        return change(productId, now -> {
            insertSku(productId, sku, now);
            return true;
        });
    }

    @Override
    public ProductSnapshot renameSku(String skuId, String specName) {
        requireText(specName, MAX_NAME, "specName");
        return change(productOf(skuId), now -> repository.updateSpecName(skuId, specName, now));
    }

    @Override
    public ProductSnapshot changePrice(String skuId, Money price) {
        requirePrice(price);
        return change(productOf(skuId),
                now -> repository.updatePrice(skuId, price.amountMinor(), price.currency(), now));
    }

    @Override
    public ProductSnapshot changeStatus(String productId, ProductStatus status) {
        return transaction.execute(tx -> {
            ProductStatus current = lock(productId);
            if (current == status) {
                return snapshot(productId);
            }
            if (!current.canChangeTo(status)) {
                throw new CatalogException(Reason.INVALID_STATUS_CHANGE,
                        "Product " + productId + " cannot change from " + current + " to " + status);
            }
            return change(productId, now -> {
                repository.updateStatus(productId, status, now);
                return true;
            });
        });
    }

    @Override
    public ProductSnapshot changeSkuStatus(String skuId, SkuStatus status) {
        return change(productOf(skuId), now -> repository.updateSkuStatus(skuId, status, now));
    }

    @Override
    public List<ProductSnapshot> findProducts(Collection<String> productIds) {
        return productIds.isEmpty() ? List.of() : repository.findProducts(productIds);
    }

    @Override
    public List<String> listProductIds(String afterProductId, int limit) {
        return repository.listProductIds(afterProductId, limit);
    }

    @Override
    public List<SkuOffer> findSkus(Collection<String> skuIds) {
        return skuIds.isEmpty() ? List.of() : repository.findSkus(skuIds);
    }

    /** @param modification returns false if it changed nothing */
    private ProductSnapshot change(String productId, Predicate<OffsetDateTime> modification) {
        return transaction.execute(tx -> {
            lock(productId);
            OffsetDateTime now = now();
            if (!modification.test(now)) {
                return snapshot(productId);
            }
            repository.incrementVersion(productId, now);
            return writeEvent(productId, now);
        });
    }

    private ProductSnapshot writeEvent(String productId, OffsetDateTime now) {
        ProductSnapshot product = snapshot(productId);
        outbox.write(EventTopics.CATALOG_EVENTS_V1, EventEnvelope.<ProductSnapshot>builder()
                .eventId(eventIds.generate())
                .eventType(CatalogEvents.PRODUCT_CHANGED)
                .schemaVersion(CatalogEvents.PRODUCT_CHANGED_SCHEMA_VERSION)
                .source("mercato/catalog")
                .occurredAt(now.toInstant())
                .aggregateType("product")
                .aggregateId(productId)
                .aggregateVersion(product.version())
                .partitionKey(productId)
                .idempotencyKey(productId + ":v" + product.version() + ":changed")
                .correlationId(CorrelationId.current())
                .data(product)
                .build());
        return product;
    }

    private ProductStatus lock(String productId) {
        return repository.lockProduct(productId).orElseThrow(() ->
                new CatalogException(Reason.PRODUCT_NOT_FOUND, "Product " + productId + " does not exist"));
    }

    private ProductSnapshot snapshot(String productId) {
        return repository.findProducts(List.of(productId)).getFirst();
    }

    private String productOf(String skuId) {
        return repository.findProductIdOfSku(skuId).orElseThrow(() ->
                new CatalogException(Reason.SKU_NOT_FOUND, "SKU " + skuId + " does not exist"));
    }

    private Category requireCategory(String categoryId) {
        return repository.findCategory(categoryId).orElseThrow(() ->
                new CatalogException(Reason.CATEGORY_NOT_FOUND, "Category " + categoryId + " does not exist"));
    }

    private void insertSku(String productId, NewSku sku, OffsetDateTime now) {
        if (!repository.insertSku(productId, sku, now)) {
            throw duplicate(sku.skuId());
        }
    }

    /** PostgreSQL keeps microseconds; truncating here keeps events identical to the stored rows. */
    private OffsetDateTime now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    }

    private static CatalogException duplicate(String id) {
        return new CatalogException(Reason.DUPLICATE_ID, "ID " + id + " is already in use");
    }

    private static void requireDetails(String title, String description) {
        requireText(title, MAX_NAME, "title");
        if (description == null || description.length() > MAX_DESCRIPTION) {
            throw new IllegalArgumentException(
                    "description must not be null or longer than " + MAX_DESCRIPTION + " characters");
        }
    }

    private static void requireValid(NewSku sku) {
        requireId(sku.skuId(), "skuId");
        requireId(sku.sellerId(), "sellerId");
        requireText(sku.specName(), MAX_NAME, "specName");
        requirePrice(sku.price());
    }

    private static void requirePrice(Money price) {
        if (price == null || !"TWD".equals(price.currency())
                || price.amountMinor() <= 0 || price.amountMinor() % 100 != 0) {
            throw new IllegalArgumentException("price must be a positive whole-dollar TWD amount, got: " + price);
        }
    }

    private static void requireId(String value, String field) {
        if (!isId(value)) {
            throw new IllegalArgumentException(field + " must match " + ID.pattern() + ", got: " + value);
        }
    }

    private static void requireText(String value, int maxLength, String field) {
        if (value == null || value.isBlank() || value.length() > maxLength) {
            throw new IllegalArgumentException(
                    field + " must not be blank or longer than " + maxLength + " characters");
        }
    }
}
