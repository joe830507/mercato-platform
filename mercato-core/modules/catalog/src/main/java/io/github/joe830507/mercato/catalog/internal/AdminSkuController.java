package io.github.joe830507.mercato.catalog.internal;

import static io.github.joe830507.mercato.catalog.internal.AdminProductController.elements;
import static io.github.joe830507.mercato.catalog.internal.AdminProductController.expectedVersion;
import static io.github.joe830507.mercato.catalog.internal.AdminProductController.money;

import io.github.joe830507.mercato.catalog.api.CatalogException;
import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.NewSku;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.SkuAttribute;
import io.github.joe830507.mercato.catalog.api.SkuSnapshot;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import io.github.joe830507.mercato.catalog.internal.AdminProductController.AdminProductResponse;
import io.github.joe830507.mercato.catalog.internal.AdminProductController.SkuRequest;
import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.libs.eventenvelope.Money;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** The SKUs of the admin API. Each answers with the whole product, whose version every change goes by. */
@RestController
@RequestMapping("/api/v1/admin/catalog/products/{productId}/skus")
class AdminSkuController {

    private static final String WRITE = "hasAuthority('" + Permissions.CATALOG_PRODUCT_WRITE + "')";
    private static final String PUBLISH = "hasAuthority('" + Permissions.CATALOG_PRODUCT_PUBLISH + "')";
    /** Every one must be present in an update, so that leaving one out does not clear it. */
    private static final List<String> UPDATE_FIELDS = List.of("skuCode", "attributes", "imageUrl", "expectedVersion");

    private final CatalogModuleApi catalog;
    private final AdminProductController products;
    private final AdminWrites writes;
    private final ObjectMapper json;
    private final Counter priceRises;
    private final Counter priceDrops;
    private final DistributionSummary priceDropRatio;
    private final Counter deactivations;

    AdminSkuController(
            CatalogModuleApi catalog,
            AdminProductController products,
            AdminWrites writes,
            ObjectMapper json,
            MeterRegistry meterRegistry) {
        this.catalog = catalog;
        this.products = products;
        this.writes = writes;
        this.json = json;
        // Registered up front, so that each series starts at zero.
        this.priceRises = meterRegistry.counter("mercato_catalog_price_changes_total", "direction", "up");
        this.priceDrops = meterRegistry.counter("mercato_catalog_price_changes_total", "direction", "down");
        // A bucket counts values up to its bound inclusive. These lie just below the alert thresholds of 50%
        // and 90%, so that a drop of exactly that much is counted above them.
        this.priceDropRatio = DistributionSummary.builder("mercato_catalog_price_drop_ratio")
                .serviceLevelObjectives(0.1, 0.3, 0.499999, 0.7, 0.899999)
                .register(meterRegistry);
        this.deactivations =
                meterRegistry.counter("mercato_catalog_status_changes_total", "action", "sku_deactivate");
    }

    record CreateSkuRequest(
            String skuCode, List<SkuAttribute> attributes, String imageUrl, BigDecimal priceMinor, String currency,
            SkuStatus status, Long expectedVersion, String reason) {
    }

    record UpdateSkuRequest(
            String skuCode, List<SkuAttribute> attributes, String imageUrl, Long expectedVersion, String reason) {
    }

    record ChangePriceRequest(BigDecimal priceMinor, String currency, Long expectedVersion, String reason) {
    }

    record SkuStatusRequest(Long expectedVersion, String reason) {
    }

    /** One SKU as it was before a command and after it. */
    private record Result(AdminProductResponse response, SkuSnapshot before, SkuSnapshot after) {
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize(WRITE)
    AdminProductResponse create(@PathVariable String productId, @RequestBody CreateSkuRequest request) {
        var command = new AdminWrites.Command(
                "SKU_CREATE", "sku", null, Fields.reason(request.reason()), productId);
        long expectedVersion = expectedVersion(request.expectedVersion());
        NewSku sku = products.newSku(new SkuRequest(
                request.skuCode(), request.attributes(), request.imageUrl(), request.priceMinor(),
                request.currency(), request.status()));
        return writes.run(command, () -> {
            ProductSnapshot after = catalog.addSku(productId, expectedVersion, sku);
            return new AdminWrites.Change<>(
                    products.response(after), sku.skuId(), null, audited(after, sku(after, sku.skuId())), true);
        });
    }

    @PutMapping("/{skuId}")
    @PreAuthorize(WRITE)
    AdminProductResponse update(
            @PathVariable String productId, @PathVariable String skuId, @RequestBody ObjectNode body) {
        for (String field : UPDATE_FIELDS) {
            if (!body.has(field)) {
                throw new IllegalArgumentException(field + " is required");
            }
        }
        UpdateSkuRequest request;
        try {
            request = json.treeToValue(body, UpdateSkuRequest.class);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Malformed request body", ex);
        }
        var command = new AdminWrites.Command(
                "SKU_UPDATE", "sku", skuId, Fields.reason(request.reason()), productId);
        long expectedVersion = expectedVersion(request.expectedVersion());
        if (request.attributes() == null) {
            throw new IllegalArgumentException("attributes must not be null");
        }
        // Malformed content is refused before the SKU is looked for, as for every other command.
        String code = Fields.skuCode(request.skuCode());
        List<SkuAttribute> attributes = Fields.attributes(elements(request.attributes(), "attributes"));
        String imageUrl = request.imageUrl() == null ? null : Fields.imageUrl(request.imageUrl());
        return change(command, before -> catalog.updateSku(skuId, expectedVersion, code, attributes, imageUrl))
                .response();
    }

    @PostMapping("/{skuId}/price")
    @PreAuthorize(WRITE)
    AdminProductResponse changePrice(
            @PathVariable String productId, @PathVariable String skuId, @RequestBody ChangePriceRequest request) {
        var command = new AdminWrites.Command(
                "SKU_PRICE_CHANGE", "sku", skuId, Fields.reason(request.reason()), productId);
        long expectedVersion = expectedVersion(request.expectedVersion());
        Money price = Fields.price(money(request.priceMinor(), request.currency()));
        Result result = change(command, before -> catalog.changePrice(skuId, expectedVersion, price));
        // Only reached once the transaction has committed.
        long from = result.before().priceMinor();
        long to = result.after().priceMinor();
        if (to > from) {
            priceRises.increment();
        } else if (to < from) {
            priceDrops.increment();
            priceDropRatio.record((double) (from - to) / from);
        }
        return result.response();
    }

    @PostMapping("/{skuId}/activate")
    @PreAuthorize(PUBLISH)
    AdminProductResponse activate(
            @PathVariable String productId, @PathVariable String skuId, @RequestBody SkuStatusRequest request) {
        return changeStatus("SKU_ACTIVATE", productId, skuId, SkuStatus.ACTIVE, request).response();
    }

    @PostMapping("/{skuId}/deactivate")
    @PreAuthorize(PUBLISH)
    AdminProductResponse deactivate(
            @PathVariable String productId, @PathVariable String skuId, @RequestBody SkuStatusRequest request) {
        Result result = changeStatus("SKU_DEACTIVATE", productId, skuId, SkuStatus.INACTIVE, request);
        if (result.before().status() != result.after().status()) {
            deactivations.increment();
        }
        return result.response();
    }

    private Result changeStatus(
            String action, String productId, String skuId, SkuStatus status, SkuStatusRequest request) {
        var command = new AdminWrites.Command(action, "sku", skuId, Fields.reason(request.reason()), productId);
        long expectedVersion = expectedVersion(request.expectedVersion());
        return change(command, before -> catalog.changeSkuStatus(skuId, expectedVersion, status));
    }

    /**
     * Runs a command on the SKU named in the URL. The catalog goes by the SKU ID alone, so that the SKU
     * belongs to the product of the URL is checked here, before anything is changed.
     */
    private Result change(AdminWrites.Command command, Function<ProductSnapshot, ProductSnapshot> modification) {
        return writes.run(command, () -> {
            ProductSnapshot before = products.lock(command.productId());
            if (before == null) {
                throw new CatalogException(CatalogException.Reason.PRODUCT_NOT_FOUND, "Product does not exist");
            }
            SkuSnapshot old = sku(before, command.targetId());
            ProductSnapshot after = modification.apply(before);
            SkuSnapshot changed = sku(after, command.targetId());
            return new AdminWrites.Change<>(
                    new Result(products.response(after), old, changed), command.targetId(), audited(before, old),
                    audited(after, changed), after.version() != before.version());
        });
    }

    private static SkuSnapshot sku(ProductSnapshot product, String skuId) {
        return product.skus().stream()
                .filter(sku -> sku.skuId().equals(skuId))
                .findFirst()
                .orElseThrow(() -> new CatalogException(
                        CatalogException.Reason.SKU_NOT_FOUND, "SKU does not exist in this product"));
    }

    /** The version is the product's: SKUs have none of their own. */
    private static Map<String, Object> audited(ProductSnapshot product, SkuSnapshot sku) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("status", sku.status().name());
        state.put("version", product.version());
        state.put("skuCode", sku.skuCode());
        state.put("specName", sku.specName());
        state.put("priceMinor", sku.priceMinor());
        state.put("currency", sku.currency());
        state.put("priceVersion", sku.priceVersion());
        state.put("imageUrl", sku.imageUrl());
        return state;
    }
}
