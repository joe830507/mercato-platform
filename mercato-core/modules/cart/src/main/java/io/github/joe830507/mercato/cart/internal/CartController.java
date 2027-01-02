package io.github.joe830507.mercato.cart.internal;

import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.api.Permissions;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * The buyer's own cart. The buyer is the token subject; nothing in a request can name another one.
 *
 * <p>Bodies are read as a tree, so that no value is converted: {@code 1.0}, {@code 1e0} and {@code "1"} stay
 * what they were and are refused, whatever the application's Jackson settings are.
 */
@RestController
@RequestMapping("/api/v1/cart")
@PreAuthorize("hasAuthority('" + Permissions.CART_OWN_MANAGE + "')")
class CartController {

    private static final Pattern SKU_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final CartService cart;
    private final CartLimits limits;
    private final ActorContext actorContext;

    CartController(CartService cart, CartLimits limits, ActorContext actorContext) {
        this.cart = cart;
        this.limits = limits;
        this.actorContext = actorContext;
    }

    @GetMapping
    CartView view() {
        return cart.view(buyerId());
    }

    @PostMapping("/items")
    CartView add(@RequestBody JsonNode body) {
        JsonNode sku = body.get("skuId");
        if (sku == null || sku.isNull()) {
            throw CartProblem.invalid("skuId", "REQUIRED", "skuId is required");
        }
        String skuId = requireSkuId(sku.isString() ? sku.stringValue() : null);
        int quantity = requireQuantity(body);
        if (quantity > limits.maxQtyPerSku()) {
            throw CartService.overLimit();
        }
        return cart.add(buyerId(), skuId, quantity);
    }

    /** The limit is checked later: lowering or keeping a quantity above it is allowed. */
    @PutMapping("/items/{skuId}")
    CartView setQuantity(@PathVariable String skuId, @RequestBody JsonNode body) {
        String id = requireSkuId(skuId);
        int quantity = requireQuantity(body);
        return cart.setQuantity(buyerId(), id, quantity);
    }

    @DeleteMapping("/items/{skuId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@PathVariable String skuId) {
        String id = requireSkuId(skuId);
        cart.remove(buyerId(), id);
    }

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void clear() {
        cart.clear(buyerId());
    }

    private String buyerId() {
        return actorContext.requirePermission(Permissions.CART_OWN_MANAGE).subjectId();
    }

    private static String requireSkuId(String skuId) {
        if (skuId == null || !SKU_ID.matcher(skuId).matches()) {
            throw CartProblem.invalid("skuId", "INVALID_FORMAT", "skuId must be 1 to 64 letters, digits, _ or -");
        }
        return skuId;
    }

    private static int requireQuantity(JsonNode body) {
        JsonNode quantity = body.get("quantity");
        if (quantity == null || quantity.isNull()) {
            throw CartProblem.invalid("quantity", "REQUIRED", "quantity is required");
        }
        // isInt is false for decimals, strings, booleans and integers beyond int.
        if (!quantity.isInt() || quantity.intValue() < 1) {
            throw CartProblem.invalid("quantity", "INVALID_VALUE", "quantity must be a positive JSON integer");
        }
        return quantity.intValue();
    }
}
