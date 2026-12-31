package io.github.joe830507.mercato.inventory.internal;

import io.github.joe830507.mercato.inventory.api.InventoryModuleApi;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Public buyer-facing stock check. It says only whether a SKU is in stock, never how much. Invalid input is
 * answered by the application-wide exception handler.
 */
@RestController
@RequestMapping("/api/v1/inventory")
class AvailabilityController {

    private static final int MAX_SKU_IDS = 100;
    private static final Pattern SKU_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final InventoryModuleApi inventory;

    AvailabilityController(InventoryModuleApi inventory) {
        this.inventory = inventory;
    }

    record AvailabilityResponse(List<Item> items) {
    }

    record Item(String skuId, boolean inStock) {
    }

    @GetMapping("/availability")
    ResponseEntity<AvailabilityResponse> availability(@RequestParam String skuIds) {
        Set<String> requested = parse(skuIds);
        Set<String> inStock = inventory.findInStockSkuIds(requested);
        List<Item> items = requested.stream().map(id -> new Item(id, inStock.contains(id))).toList();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new AvailabilityResponse(items));
    }

    /** Repeated IDs are merged, keeping the order of first appearance, before the limit applies. */
    private static Set<String> parse(String skuIds) {
        // The limit of -1 keeps trailing empty items, so that "a," is rejected like "a,,b".
        Set<String> parsed = new LinkedHashSet<>(Arrays.asList(skuIds.split(",", -1)));
        if (!parsed.stream().allMatch(id -> SKU_ID.matcher(id).matches())) {
            throw new IllegalArgumentException("skuIds must be a comma-separated list of SKU IDs");
        }
        if (parsed.size() > MAX_SKU_IDS) {
            throw new IllegalArgumentException("skuIds must hold at most " + MAX_SKU_IDS + " SKU IDs");
        }
        return parsed;
    }
}
