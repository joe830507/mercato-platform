package io.github.joe830507.mercato.catalog.internal;

import io.github.joe830507.mercato.catalog.api.CatalogEvents;
import io.github.joe830507.mercato.catalog.api.CatalogException;
import io.github.joe830507.mercato.catalog.api.CatalogException.Reason;
import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.CatalogText;
import io.github.joe830507.mercato.catalog.api.Category;
import io.github.joe830507.mercato.catalog.api.CategorySnapshot;
import io.github.joe830507.mercato.catalog.api.NewCategory;
import io.github.joe830507.mercato.catalog.api.NewProduct;
import io.github.joe830507.mercato.catalog.api.NewSku;
import io.github.joe830507.mercato.catalog.api.ProductImage;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuAttribute;
import io.github.joe830507.mercato.catalog.api.SkuOffer;
import io.github.joe830507.mercato.catalog.api.SkuSnapshot;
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
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The only way the catalog is written. Every change to a product goes through {@link #change}: lock,
 * check, modify, bump the version, write the event. Locks are always taken category first, then product.
 *
 * <p>Checks run in this order: malformed input and unknown categories, unknown targets, archived
 * products, the expected version, the SKU limit, "nothing to change", and then the other rules in the
 * order of {@link Reason}.
 */
@Service
class CatalogService implements CatalogModuleApi {

    private static final int MAX_CATEGORY_DEPTH = 3;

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

    @Override
    public Category createCategory(NewCategory category) {
        String categoryId = Fields.id(category.categoryId(), "categoryId");
        String parentId = category.parentId();
        String name = Fields.categoryName(category.name());
        return transaction.execute(tx -> {
            List<String> path = new ArrayList<>();
            if (parentId != null) {
                path.addAll(repository.lockCategory(parentId).orElseThrow(() -> unknownCategory(parentId)).path());
                if (path.size() >= MAX_CATEGORY_DEPTH) {
                    throw new IllegalArgumentException("categories have at most " + MAX_CATEGORY_DEPTH + " levels");
                }
                if (repository.hasProducts(parentId)) {
                    throw new CatalogException(Reason.CATEGORY_HAS_PRODUCTS, "Category " + parentId + " has products");
                }
            }
            path.add(categoryId);
            String nameKey = CatalogText.normalize(name);
            requireFreeName(parentId, nameKey, categoryId, name);
            Category created = new Category(categoryId, parentId, name, List.copyOf(path), 1);
            OffsetDateTime now = now();
            if (!unique(null, () -> repository.insertCategory(created, nameKey, now))) {
                throw duplicate(categoryId);
            }
            writeCategoryEvent(created, false, now);
            return created;
        });
    }

    @Override
    public Category renameCategory(String categoryId, long expectedVersion, String name) {
        String newName = Fields.categoryName(name);
        return transaction.execute(tx -> {
            Category current = lockCategory(categoryId, expectedVersion);
            if (current.name().equals(newName)) {
                return current;
            }
            String nameKey = CatalogText.normalize(newName);
            requireFreeName(current.parentId(), nameKey, categoryId, newName);
            OffsetDateTime now = now();
            unique(null, () -> {
                repository.renameCategory(categoryId, newName, nameKey, now);
                return true;
            });
            Category renamed = new Category(
                    categoryId, current.parentId(), newName, current.path(), current.version() + 1);
            writeCategoryEvent(renamed, false, now);
            return renamed;
        });
    }

    @Override
    public void deleteCategory(String categoryId, long expectedVersion) {
        transaction.executeWithoutResult(tx -> {
            Category current = lockCategory(categoryId, expectedVersion);
            if (repository.hasSubcategories(categoryId)) {
                throw new CatalogException(
                        Reason.CATEGORY_HAS_CHILDREN, "Category " + categoryId + " has subcategories");
            }
            if (repository.hasProducts(categoryId)) {
                throw new CatalogException(Reason.CATEGORY_HAS_PRODUCTS, "Category " + categoryId + " has products");
            }
            repository.deleteCategory(categoryId);
            writeCategoryEvent(new Category(categoryId, current.parentId(), current.name(), current.path(),
                    current.version() + 1), true, now());
        });
    }

    @Override
    public List<Category> listCategories() {
        return repository.listCategories();
    }

    @Override
    public ProductSnapshot createProduct(NewProduct product) {
        String productId = Fields.id(product.productId(), "productId");
        String sellerId = Fields.id(product.sellerId(), "sellerId");
        String title = Fields.title(product.title());
        String description = Fields.description(product.description());
        String brand = Fields.brand(product.brand());
        List<ProductImage> images = Fields.images(product.images());
        if (product.skus().size() > Fields.MAX_SKUS) {
            throw tooManySkus();
        }
        List<NewSku> skus = product.skus().stream().map(Fields::sku).toList();
        return transaction.execute(tx -> {
            repository.lockCategoryShared(product.categoryId())
                    .orElseThrow(() -> unknownCategory(product.categoryId()));
            requireLeaf(product.categoryId());
            requireDistinct(sellerId, skus);
            OffsetDateTime now = now();
            if (!repository.insertProduct(
                    productId, sellerId, product.categoryId(), title, description, brand, now)) {
                throw duplicate(productId);
            }
            repository.replaceImages(productId, images);
            // Always in the same order, so two products with the same codes cannot deadlock.
            IntStream.range(0, skus.size()).boxed()
                    .sorted(Comparator.comparing((Integer i) -> lower(skus.get(i).skuCode())))
                    .forEach(i -> insertSku(productId, sellerId, i + 1, skus.get(i), skuField(i, "skuCode"), now));
            return writeProductEvent(productId, now);
        });
    }

    @Override
    public ProductSnapshot updateProduct(
            String productId, long expectedVersion, String categoryId, String title, String description,
            String brand, List<ProductImage> images) {
        String newTitle = Fields.title(title);
        String newDescription = Fields.description(description);
        String newBrand = Fields.brand(brand);
        List<ProductImage> newImages = Fields.images(images);
        return transaction.execute(tx -> {
            // The category is locked before the product even if it turns out not to change.
            repository.lockCategoryShared(categoryId).orElseThrow(() -> unknownCategory(categoryId));
            Predicate<ProductSnapshot> onlyMoves = current -> current.title().equals(newTitle)
                    && current.description().equals(newDescription)
                    && Objects.equals(current.brand(), newBrand)
                    && current.images().equals(newImages);
            return change(productId, expectedVersion, onlyMoves, (current, now) -> {
                boolean moves = !current.categoryId().equals(categoryId);
                if (!moves && onlyMoves.test(current)) {
                    return false;
                }
                if (moves) {
                    requireLeaf(categoryId);
                }
                if (current.status() == ProductStatus.ACTIVE && newImages.isEmpty() && !current.images().isEmpty()) {
                    throw new CatalogException(Reason.PRIMARY_IMAGE_REQUIRED,
                            "Product " + productId + " is listed and must keep a primary image");
                }
                repository.updateDetails(productId, categoryId, newTitle, newDescription, newBrand);
                repository.replaceImages(productId, newImages);
                return true;
            });
        });
    }

    @Override
    public ProductSnapshot addSku(String productId, long expectedVersion, NewSku sku) {
        NewSku added = Fields.sku(sku);
        return change(productId, expectedVersion, current -> false, (current, now) -> {
            if (current.skus().size() >= Fields.MAX_SKUS) {
                throw tooManySkus();
            }
            requireSpecFits(current.skus(), added.attributes());
            requireFreeCode(current.sellerId(), added.skuCode(), added.skuId(), "skuCode");
            insertSku(productId, current.sellerId(), current.skus().size() + 1, added, "skuCode", now);
            return true;
        });
    }

    @Override
    public ProductSnapshot updateSku(
            String skuId, long expectedVersion, String skuCode, List<SkuAttribute> attributes, String imageUrl) {
        String newCode = Fields.skuCode(skuCode);
        List<SkuAttribute> newAttributes = Fields.attributes(attributes);
        String newImage = imageUrl == null ? null : Fields.imageUrl(imageUrl);
        return change(productOf(skuId), expectedVersion, current -> false, (current, now) -> {
            SkuSnapshot sku = skuOf(current, skuId);
            if (sku.skuCode().equals(newCode) && sku.attributes().equals(newAttributes)
                    && Objects.equals(sku.imageUrl(), newImage)) {
                return false;
            }
            requireSpecFits(current.skus().stream().filter(s -> !s.skuId().equals(skuId)).toList(), newAttributes);
            requireFreeCode(current.sellerId(), newCode, skuId, "skuCode");
            unique("skuCode", () -> {
                repository.updateSku(skuId, newCode, newAttributes, newImage, now);
                return true;
            });
            return true;
        });
    }

    @Override
    public ProductSnapshot changePrice(String skuId, long expectedVersion, Money price) {
        Money newPrice = Fields.price(price);
        return change(productOf(skuId), expectedVersion, current -> false, (current, now) -> {
            SkuSnapshot sku = skuOf(current, skuId);
            if (sku.priceMinor() == newPrice.amountMinor() && sku.currency().equals(newPrice.currency())) {
                return false;
            }
            repository.updatePrice(skuId, newPrice.amountMinor(), newPrice.currency(), now);
            return true;
        });
    }

    @Override
    public ProductSnapshot changeStatus(String productId, long expectedVersion, ProductStatus status) {
        Objects.requireNonNull(status, "status must not be null");
        return change(productId, expectedVersion, current -> false, (current, now) -> {
            if (current.status() == status) {
                return false;
            }
            if (!current.status().canChangeTo(status)) {
                throw new CatalogException(Reason.INVALID_STATUS_TRANSITION,
                        "Product " + productId + " cannot change from " + current.status() + " to " + status);
            }
            if (status == ProductStatus.ACTIVE) {
                if (current.skus().stream().noneMatch(s -> s.status() == SkuStatus.ACTIVE)) {
                    throw new CatalogException(Reason.NO_ACTIVE_SKU, "Product " + productId + " has no active SKU");
                }
                if (current.images().isEmpty()) {
                    throw new CatalogException(
                            Reason.PRIMARY_IMAGE_REQUIRED, "Product " + productId + " has no primary image");
                }
            }
            repository.updateStatus(productId, status, now);
            return true;
        });
    }

    @Override
    public ProductSnapshot changeSkuStatus(String skuId, long expectedVersion, SkuStatus status) {
        Objects.requireNonNull(status, "status must not be null");
        return change(productOf(skuId), expectedVersion, current -> false, (current, now) -> {
            if (skuOf(current, skuId).status() == status) {
                return false;
            }
            if (status == SkuStatus.INACTIVE && current.status() == ProductStatus.ACTIVE
                    && current.skus().stream()
                            .noneMatch(s -> !s.skuId().equals(skuId) && s.status() == SkuStatus.ACTIVE)) {
                throw new CatalogException(Reason.LAST_ACTIVE_SKU,
                        "SKU " + skuId + " is the last active one of a listed product");
            }
            repository.updateSkuStatus(skuId, status, now);
            return true;
        });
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

    /**
     * @param allowedWhenArchived whether this command may still run on an archived product
     * @param modification gets the product as read under its lock; returns false if it changed nothing
     */
    private ProductSnapshot change(
            String productId, long expectedVersion, Predicate<ProductSnapshot> allowedWhenArchived,
            BiPredicate<ProductSnapshot, OffsetDateTime> modification) {
        return transaction.execute(tx -> {
            if (!repository.lockProduct(productId)) {
                throw new CatalogException(Reason.PRODUCT_NOT_FOUND, "Product " + productId + " does not exist");
            }
            // A second statement: the one that waited for the lock may still see what was there before.
            ProductSnapshot current = snapshot(productId);
            if (current.status() == ProductStatus.ARCHIVED && !allowedWhenArchived.test(current)) {
                throw new CatalogException(
                        Reason.INVALID_STATUS_TRANSITION, "Product " + productId + " is archived");
            }
            requireVersion("Product " + productId, expectedVersion, current.version());
            OffsetDateTime now = now();
            if (!modification.test(current, now)) {
                return current;
            }
            repository.incrementVersion(productId, now);
            return writeProductEvent(productId, now);
        });
    }

    private Category lockCategory(String categoryId, long expectedVersion) {
        Category current = repository.lockCategory(categoryId).orElseThrow(() -> unknownCategory(categoryId));
        requireVersion("Category " + categoryId, expectedVersion, current.version());
        return current;
    }

    private static void requireVersion(String target, long expected, long current) {
        if (expected != current) {
            throw CatalogException.versionConflict(
                    target + " is at version " + current + ", not " + expected, current);
        }
    }

    private void requireLeaf(String categoryId) {
        if (repository.hasSubcategories(categoryId)) {
            throw new CatalogException(Reason.CATEGORY_NOT_LEAF, "Category " + categoryId + " has subcategories");
        }
    }

    private void requireFreeName(String parentId, String nameKey, String categoryId, String name) {
        if (repository.categoryNameExists(parentId, nameKey, categoryId)) {
            throw new CatalogException(Reason.CATEGORY_NAME_EXISTS, "Category name " + name + " is already in use");
        }
    }

    /** The SKUs of one new product must be consistent among themselves and use free codes. */
    private void requireDistinct(String sellerId, List<NewSku> skus) {
        Set<String> expected = skus.isEmpty() ? Set.of() : names(skus.getFirst().attributes());
        for (int i = 1; i < skus.size(); i++) {
            if (!names(skus.get(i).attributes()).equals(expected)) {
                throw specNamesMismatch(skuField(i, "attributes"));
            }
        }
        Set<String> specKeys = new HashSet<>();
        for (int i = 0; i < skus.size(); i++) {
            if (!specKeys.add(SpecKey.of(skus.get(i).attributes()))) {
                throw specDuplicate(skuField(i, "attributes"));
            }
        }
        Set<String> codes = new HashSet<>();
        for (int i = 0; i < skus.size(); i++) {
            if (!codes.add(lower(skus.get(i).skuCode()))) {
                throw CatalogException.atField(
                        Reason.SKU_CODE_EXISTS, "SKU codes must differ", skuField(i, "skuCode"));
            }
        }
        for (int i = 0; i < skus.size(); i++) {
            requireFreeCode(sellerId, skus.get(i).skuCode(), skus.get(i).skuId(), skuField(i, "skuCode"));
        }
    }

    /** @param others every other SKU of the product, retired ones included */
    private static void requireSpecFits(List<SkuSnapshot> others, List<SkuAttribute> attributes) {
        Set<String> names = names(attributes);
        if (others.stream().anyMatch(sku -> !names(sku.attributes()).equals(names))) {
            throw specNamesMismatch("attributes");
        }
        String specKey = SpecKey.of(attributes);
        if (others.stream().anyMatch(sku -> SpecKey.of(sku.attributes()).equals(specKey))) {
            throw specDuplicate("attributes");
        }
    }

    private void requireFreeCode(String sellerId, String skuCode, String skuId, String field) {
        if (repository.skuCodeExists(sellerId, skuCode, skuId)) {
            throw CatalogException.atField(
                    Reason.SKU_CODE_EXISTS, "SKU code " + skuCode + " is already in use", field);
        }
    }

    private void insertSku(
            String productId, String sellerId, int position, NewSku sku, String codeField, OffsetDateTime now) {
        if (!unique(codeField, () -> repository.insertSku(productId, sellerId, position, sku, now))) {
            throw duplicate(sku.skuId());
        }
    }

    /**
     * Products and root categories share no lock, so two writers can pass the checks above with the same
     * code or name. The unique index stops the second one.
     */
    private static <T> T unique(String skuCodeField, Supplier<T> write) {
        try {
            return write.get();
        } catch (DuplicateKeyException ex) {
            String message = String.valueOf(ex.getMostSpecificCause().getMessage());
            if (message.contains("uq_sku_seller_code")) {
                throw CatalogException.atField(Reason.SKU_CODE_EXISTS, "SKU code is already in use", skuCodeField);
            }
            if (message.contains("uq_category_parent_name")) {
                throw new CatalogException(Reason.CATEGORY_NAME_EXISTS, "Category name is already in use");
            }
            throw ex;
        }
    }

    private ProductSnapshot writeProductEvent(String productId, OffsetDateTime now) {
        ProductSnapshot product = snapshot(productId);
        write(CatalogEvents.PRODUCT_CHANGED, CatalogEvents.PRODUCT_CHANGED_SCHEMA_VERSION, "product", productId,
                product.version(), productId + ":v" + product.version() + ":changed", product, now);
        return product;
    }

    private void writeCategoryEvent(Category category, boolean deleted, OffsetDateTime now) {
        String categoryId = category.categoryId();
        // Prefixed, as idempotency keys are unique across products and categories alike.
        write(CatalogEvents.CATEGORY_CHANGED, CatalogEvents.CATEGORY_CHANGED_SCHEMA_VERSION, "category", categoryId,
                category.version(), "category:" + categoryId + ":v" + category.version() + ":changed",
                new CategorySnapshot(categoryId, category.parentId(), category.name(), category.path(),
                        category.version(), deleted), now);
    }

    private <T> void write(
            String eventType, int schemaVersion, String aggregateType, String aggregateId, long version,
            String idempotencyKey, T data, OffsetDateTime now) {
        outbox.write(EventTopics.CATALOG_EVENTS_V1, EventEnvelope.<T>builder()
                .eventId(eventIds.generate())
                .eventType(eventType)
                .schemaVersion(schemaVersion)
                .source("mercato/catalog")
                .occurredAt(now.toInstant())
                .aggregateType(aggregateType)
                .aggregateId(aggregateId)
                .aggregateVersion(version)
                .partitionKey(aggregateId)
                .idempotencyKey(idempotencyKey)
                .correlationId(CorrelationId.current())
                .data(data)
                .build());
    }

    private ProductSnapshot snapshot(String productId) {
        return repository.findProducts(List.of(productId)).getFirst();
    }

    private String productOf(String skuId) {
        return repository.findProductIdOfSku(skuId).orElseThrow(() ->
                new CatalogException(Reason.SKU_NOT_FOUND, "SKU " + skuId + " does not exist"));
    }

    /** SKUs never move to another product, so it is in the one {@link #productOf} named. */
    private static SkuSnapshot skuOf(ProductSnapshot product, String skuId) {
        return product.skus().stream().filter(sku -> sku.skuId().equals(skuId)).findFirst().orElseThrow();
    }

    /** PostgreSQL keeps microseconds; truncating here keeps events identical to the stored rows. */
    private OffsetDateTime now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    }

    private static Set<String> names(List<SkuAttribute> attributes) {
        return attributes.stream().map(a -> CatalogText.normalize(a.name())).collect(Collectors.toSet());
    }

    /** The same folding as the unique index on SKU codes, which are ASCII. */
    private static String lower(String skuCode) {
        return skuCode.toLowerCase(Locale.ROOT);
    }

    private static CatalogException unknownCategory(String categoryId) {
        return new CatalogException(Reason.CATEGORY_NOT_FOUND, "Category " + categoryId + " does not exist");
    }

    private static String skuField(int index, String name) {
        return "skus[" + index + "]." + name;
    }

    private static CatalogException specNamesMismatch(String field) {
        return CatalogException.atField(
                Reason.SKU_SPEC_NAMES_MISMATCH, "SKUs must use the same attribute names", field);
    }

    private static CatalogException specDuplicate(String field) {
        return CatalogException.atField(Reason.SKU_SPEC_DUPLICATE, "Another SKU has the same attributes", field);
    }

    private static IllegalArgumentException tooManySkus() {
        return new IllegalArgumentException("a product has at most " + Fields.MAX_SKUS + " SKUs");
    }

    private static CatalogException duplicate(String id) {
        return new CatalogException(Reason.DUPLICATE_ID, "ID " + id + " is already in use");
    }
}
