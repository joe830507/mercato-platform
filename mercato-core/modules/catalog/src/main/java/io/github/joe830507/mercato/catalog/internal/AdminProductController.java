package io.github.joe830507.mercato.catalog.internal;

import io.github.joe830507.mercato.catalog.api.CatalogException;
import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.CatalogText;
import io.github.joe830507.mercato.catalog.api.NewProduct;
import io.github.joe830507.mercato.catalog.api.NewSku;
import io.github.joe830507.mercato.catalog.api.ProductImage;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuAttribute;
import io.github.joe830507.mercato.catalog.api.SkuSnapshot;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import io.github.joe830507.mercato.catalog.internal.CatalogRepository.ListPosition;
import io.github.joe830507.mercato.catalog.internal.CatalogRepository.ProductFilter;
import io.github.joe830507.mercato.catalog.internal.CatalogRepository.ProductSummary;
import io.github.joe830507.mercato.catalog.internal.CatalogRepository.Timestamps;
import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.libs.eventenvelope.Money;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** The products of the admin API: listing, reading, creating, changing and moving them between statuses. */
@RestController
@RequestMapping("/api/v1/admin/catalog/products")
class AdminProductController {

    private static final String READ = "hasAuthority('" + Permissions.CATALOG_PRODUCT_READ + "')";
    private static final String WRITE = "hasAuthority('" + Permissions.CATALOG_PRODUCT_WRITE + "')";
    private static final String PUBLISH = "hasAuthority('" + Permissions.CATALOG_PRODUCT_PUBLISH + "')";
    private static final int MAX_PAGE_SIZE = 100;
    /** Every one must be present in an update, so that leaving one out does not clear it. */
    private static final List<String> UPDATE_FIELDS =
            List.of("title", "description", "categoryId", "brand", "images", "expectedVersion");

    private final CatalogModuleApi catalog;
    private final CatalogRepository repository;
    private final AdminWrites writes;
    private final UuidV7Generator ids;
    private final ObjectMapper json;
    private final String sellerId;
    private final TransactionTemplate consistentRead;
    private final Map<ProductStatus, Counter> statusChanges;

    AdminProductController(
            CatalogModuleApi catalog,
            CatalogRepository repository,
            AdminWrites writes,
            UuidV7Generator ids,
            ObjectMapper json,
            @Value("${mercato.catalog.default-seller-id:sel_self_operated}") String sellerId,
            PlatformTransactionManager transactionManager,
            MeterRegistry meterRegistry) {
        this.catalog = catalog;
        this.repository = repository;
        this.writes = writes;
        this.ids = ids;
        this.json = json;
        this.sellerId = Fields.id(sellerId, "mercato.catalog.default-seller-id");
        // The product and its timestamps take several statements, which must see the same moment.
        this.consistentRead = new TransactionTemplate(transactionManager);
        this.consistentRead.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.consistentRead.setReadOnly(true);
        // Registered up front, so that each series starts at zero.
        this.statusChanges = Map.of(
                ProductStatus.ACTIVE, statusCounter(meterRegistry, "publish"),
                ProductStatus.INACTIVE, statusCounter(meterRegistry, "unpublish"),
                ProductStatus.ARCHIVED, statusCounter(meterRegistry, "archive"));
    }

    record ImageRequest(String url, Boolean primary) {
    }

    record SkuRequest(
            String skuCode, List<SkuAttribute> attributes, String imageUrl, BigDecimal priceMinor, String currency,
            SkuStatus status) {
    }

    record CreateProductRequest(
            String title, String description, String categoryId, String brand, List<ImageRequest> images,
            List<SkuRequest> skus, String reason) {
    }

    record UpdateProductRequest(
            String title, String description, String categoryId, String brand, List<ImageRequest> images,
            Long expectedVersion, String reason) {
    }

    record VersionedRequest(Long expectedVersion, String reason) {
    }

    record AdminProductPage(List<ProductSummary> items, String nextCursor, boolean hasMore) {
    }

    record AdminProductResponse(
            String productId, String sellerId, String categoryId, String title, String description, String brand,
            ProductStatus status, long version, Instant listedAt, Instant createdAt, Instant updatedAt,
            List<ProductImage> images, List<AdminSkuResponse> skus) {
    }

    record AdminSkuResponse(
            String skuId, String skuCode, String specName, List<SkuAttribute> attributes, String imageUrl,
            SkuStatus status, long priceMinor, String currency, long priceVersion, Instant createdAt,
            Instant updatedAt) {
    }

    @GetMapping
    @PreAuthorize(READ)
    AdminProductPage list(
            @RequestParam(required = false) ProductStatus status,
            @RequestParam(required = false) String categoryId,
            @RequestParam(required = false) String skuCode,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String cursor) {
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("size must be between 1 and " + MAX_PAGE_SIZE);
        }
        String category = given(categoryId);
        if (category != null && category.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("categoryId must not contain control characters");
        }
        ProductFilter filter = new ProductFilter(
                status, category, given(skuCode) == null ? null : Fields.skuCode(skuCode));
        ListPosition after = given(cursor) == null ? null : ProductCursor.decode(cursor, filter);
        // One extra row tells whether there is a next page.
        List<ProductSummary> found = repository.listProducts(filter, after, size + 1);
        boolean hasMore = found.size() > size;
        List<ProductSummary> items = hasMore ? found.subList(0, size) : found;
        return new AdminProductPage(
                items, hasMore ? ProductCursor.encode(items.getLast(), filter) : null, hasMore);
    }

    @GetMapping("/{productId}")
    @PreAuthorize(READ)
    AdminProductResponse get(@PathVariable String productId) {
        return consistentRead.execute(tx -> find(productId)
                .map(this::response)
                // Not through AdminWrites: reading is not audited.
                .orElseThrow(() -> AdminRejectedException.of(new CatalogException(
                        CatalogException.Reason.PRODUCT_NOT_FOUND, "Product does not exist"), false)));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize(WRITE)
    AdminProductResponse create(@RequestBody CreateProductRequest request) {
        var command = new AdminWrites.Command("PRODUCT_CREATE", "product", null, Fields.reason(request.reason()));
        String productId = newId("prd_");
        NewProduct product = new NewProduct(
                productId,
                sellerId,
                request.categoryId(),
                request.title(),
                Objects.requireNonNullElse(request.description(), ""),
                request.brand(),
                images(request.images()),
                elements(request.skus(), "skus").stream().map(this::newSku).toList());
        return writes.run(command, () -> {
            ProductSnapshot created = catalog.createProduct(product);
            return new AdminWrites.Change<>(
                    response(created), productId, null, audited(created), true,
                    changedContent(!created.description().isEmpty(), !created.images().isEmpty()));
        });
    }

    @PutMapping("/{productId}")
    @PreAuthorize(WRITE)
    AdminProductResponse update(@PathVariable String productId, @RequestBody ObjectNode body) {
        for (String field : UPDATE_FIELDS) {
            if (!body.has(field)) {
                throw new IllegalArgumentException(field + " is required");
            }
        }
        UpdateProductRequest request;
        try {
            request = json.treeToValue(body, UpdateProductRequest.class);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Malformed request body", ex);
        }
        var command = new AdminWrites.Command(
                "PRODUCT_UPDATE", "product", productId, Fields.reason(request.reason()));
        long expectedVersion = expectedVersion(request.expectedVersion());
        if (request.images() == null) {
            throw new IllegalArgumentException("images must not be null");
        }
        List<ProductImage> images = images(request.images());
        return writes.run(command, () -> {
            // The locks of the command, in its order, so that this is exactly the state it changes.
            repository.lockCategoryShared(request.categoryId());
            ProductSnapshot before = lock(productId);
            ProductSnapshot after = catalog.updateProduct(
                    productId, expectedVersion, request.categoryId(), request.title(), request.description(),
                    request.brand(), images);
            return new AdminWrites.Change<>(
                    response(after), productId, audited(before), audited(after), after.version() != before.version(),
                    changedContent(
                            !after.description().equals(before.description()),
                            !after.images().equals(before.images())));
        });
    }

    @PostMapping("/{productId}/publish")
    @PreAuthorize(PUBLISH)
    AdminProductResponse publish(@PathVariable String productId, @RequestBody VersionedRequest request) {
        return changeStatus(
                "PRODUCT_PUBLISH", productId, ProductStatus.ACTIVE, request, Fields.reason(request.reason()));
    }

    @PostMapping("/{productId}/unpublish")
    @PreAuthorize(PUBLISH)
    AdminProductResponse unpublish(@PathVariable String productId, @RequestBody VersionedRequest request) {
        return changeStatus(
                "PRODUCT_UNPUBLISH", productId, ProductStatus.INACTIVE, request, requiredReason(request.reason()));
    }

    @PostMapping("/{productId}/archive")
    @PreAuthorize(PUBLISH)
    AdminProductResponse archive(@PathVariable String productId, @RequestBody VersionedRequest request) {
        return changeStatus(
                "PRODUCT_ARCHIVE", productId, ProductStatus.ARCHIVED, request, requiredReason(request.reason()));
    }

    private AdminProductResponse changeStatus(
            String action, String productId, ProductStatus status, VersionedRequest request, String reason) {
        var command = new AdminWrites.Command(action, "product", productId, reason);
        long expectedVersion = expectedVersion(request.expectedVersion());
        boolean[] changed = new boolean[1];
        AdminProductResponse response = writes.run(command, () -> {
            ProductSnapshot before = lock(productId);
            ProductSnapshot after = catalog.changeStatus(productId, expectedVersion, status);
            changed[0] = after.version() != before.version();
            return new AdminWrites.Change<>(
                    response(after), productId, audited(before), audited(after), changed[0]);
        });
        // Only reached once the transaction has committed.
        if (changed[0]) {
            statusChanges.get(status).increment();
        }
        return response;
    }

    /** {@code null} only for a product that does not exist, which the command then refuses. */
    ProductSnapshot lock(String productId) {
        repository.lockProduct(productId);
        // A second statement: the one that waited for the lock may still see what was there before.
        return find(productId).orElse(null);
    }

    private Optional<ProductSnapshot> find(String productId) {
        return catalog.findProducts(List.of(productId)).stream().findFirst();
    }

    AdminProductResponse response(ProductSnapshot product) {
        Timestamps times = repository.findTimestamps(product.productId());
        return new AdminProductResponse(
                product.productId(), product.sellerId(), product.categoryId(), product.title(),
                product.description(), product.brand(), product.status(), product.version(), product.listedAt(),
                times.createdAt(), times.updatedAt(), product.images(),
                product.skus().stream().map(sku -> response(sku, times.skus().get(sku.skuId()))).toList());
    }

    private static AdminSkuResponse response(SkuSnapshot sku, Timestamps times) {
        return new AdminSkuResponse(
                sku.skuId(), sku.skuCode(), sku.specName(), sku.attributes(), sku.imageUrl(), sku.status(),
                sku.priceMinor(), sku.currency(), sku.priceVersion(), times.createdAt(), times.updatedAt());
    }

    NewSku newSku(SkuRequest sku) {
        Money price = money(sku.priceMinor(), sku.currency());
        return new NewSku(
                newId("sku_"), sku.skuCode(), elements(sku.attributes(), "attributes"), sku.imageUrl(),
                sku.status(), price);
    }

    static Money money(BigDecimal priceMinor, String currency) {
        if (currency == null || priceMinor == null) {
            throw new IllegalArgumentException("priceMinor and currency are required");
        }
        try {
            return new Money(priceMinor.longValueExact(), currency);
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException("priceMinor must be an integer", ex);
        }
    }

    private static List<ProductImage> images(List<ImageRequest> images) {
        return elements(images, "images").stream()
                .map(image -> {
                    if (image.primary() == null) {
                        throw new IllegalArgumentException("primary is required for every image");
                    }
                    return new ProductImage(image.url(), image.primary());
                })
                .toList();
    }

    /** A list that is absent is empty, but none of its elements may be {@code null}. */
    static <T> List<T> elements(List<T> list, String field) {
        if (list == null) {
            return List.of();
        }
        if (list.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException(field + " must not contain null");
        }
        return list;
    }

    private String newId(String prefix) {
        return prefix + ids.generate().toString().replace("-", "");
    }

    private static String given(String filter) {
        return filter == null || CatalogText.trim(filter).isEmpty() ? null : filter;
    }

    static long expectedVersion(Long expectedVersion) {
        if (expectedVersion == null || expectedVersion < 1) {
            throw new IllegalArgumentException("expectedVersion is required and must be at least 1");
        }
        return expectedVersion;
    }

    private static String requiredReason(String reason) {
        if (reason == null) {
            throw new IllegalArgumentException("reason is required");
        }
        return Fields.reason(reason);
    }

    private static Map<String, Object> audited(ProductSnapshot product) {
        if (product == null) {
            return null;
        }
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("status", product.status().name());
        state.put("version", product.version());
        state.put("sellerId", product.sellerId());
        state.put("categoryId", product.categoryId());
        state.put("title", product.title());
        state.put("brand", product.brand());
        state.put("imageCount", product.images().size());
        state.put("skuCount", product.skus().size());
        return state;
    }

    private static Map<String, Object> changedContent(boolean description, boolean images) {
        return Map.of("descriptionChanged", description, "imagesChanged", images);
    }

    private static Counter statusCounter(MeterRegistry meterRegistry, String action) {
        return meterRegistry.counter("mercato_catalog_status_changes_total", "action", action);
    }

    /**
     * The opaque cursor of the list: the place of the last item, with a checksum over it and the filters, so
     * that one that was altered or belongs to other filters is refused.
     */
    private static final class ProductCursor {

        private static final Pattern FORMAT = Pattern.compile("-?\\d{1,10}:(\\d{1,17}):([A-Za-z0-9_-]{1,64})");

        static String encode(ProductSummary last, ProductFilter filter) {
            return encode(new ListPosition(last.createdAt(), last.productId()), filter);
        }

        private static String encode(ListPosition position, ProductFilter filter) {
            long micros = ChronoUnit.MICROS.between(Instant.EPOCH, position.createdAt());
            // The status by name: the hash code of an enum differs from one instance to another.
            int checksum = Objects.hash(
                    filter.status() == null ? null : filter.status().name(), filter.categoryId(), filter.skuCode(),
                    micros, position.productId());
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    (checksum + ":" + micros + ":" + position.productId()).getBytes(StandardCharsets.UTF_8));
        }

        static ListPosition decode(String cursor, ProductFilter filter) {
            try {
                Matcher matcher = FORMAT.matcher(
                        new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8));
                if (matcher.matches()) {
                    ListPosition position = new ListPosition(
                            Instant.EPOCH.plus(Long.parseLong(matcher.group(1)), ChronoUnit.MICROS), matcher.group(2));
                    if (encode(position, filter).equals(cursor)) {
                        return position;
                    }
                }
            } catch (IllegalArgumentException ex) {
                // Not Base64: reported below.
            }
            throw new IllegalArgumentException("cursor is invalid or belongs to a different query");
        }
    }
}
