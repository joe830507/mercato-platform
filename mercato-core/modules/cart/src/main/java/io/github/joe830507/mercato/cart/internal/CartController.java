package io.github.joe830507.mercato.cart.internal;

import io.github.joe830507.mercato.cart.api.CartModuleApi;
import io.github.joe830507.mercato.cart.api.CartView;
import io.github.joe830507.mercato.iam.api.ActorContext;
import java.util.Objects;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * Buyer-facing shopping cart REST API ({@code /api/v1/cart/**}, strictly {@code ROLE_BUYER}).
 *
 * <p>Buyer identity is always derived from {@link ActorContext#requireBuyer()} and never trusted
 * from request parameters or payloads.
 */
@RestController
@RequestMapping("/api/v1/cart")
class CartController {

    private final CartModuleApi cart;
    private final ActorContext actorContext;

    CartController(CartModuleApi cart, ActorContext actorContext) {
        this.cart = Objects.requireNonNull(cart, "cart must not be null");
        this.actorContext = Objects.requireNonNull(actorContext, "actorContext must not be null");
    }

    record AddCartItemRequest(
            String skuId,
            @JsonDeserialize(using = StrictIntegerDeserializer.class) Integer quantity
    ) {
    }

    record UpdateCartItemRequest(
            @JsonDeserialize(using = StrictIntegerDeserializer.class) Integer quantity
    ) {
    }

    @GetMapping
    CartView getCart() {
        String buyerId = actorContext.requireBuyer().subjectId();
        return cart.getCart(buyerId);
    }

    @PostMapping("/items")
    CartView addItem(@RequestBody AddCartItemRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Request body must not be null");
        }
        if (request.quantity() == null) {
            throw new IllegalArgumentException("quantity must not be null");
        }
        CartService.validateSkuId(request.skuId());
        String buyerId = actorContext.requireBuyer().subjectId();
        return cart.addItem(buyerId, request.skuId(), request.quantity());
    }

    @PutMapping("/items/{skuId}")
    CartView updateItemQuantity(@PathVariable String skuId, @RequestBody UpdateCartItemRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Request body must not be null");
        }
        if (request.quantity() == null) {
            throw new IllegalArgumentException("quantity must not be null");
        }
        CartService.validateSkuId(skuId);
        String buyerId = actorContext.requireBuyer().subjectId();
        return cart.updateItemQuantity(buyerId, skuId, request.quantity());
    }

    @DeleteMapping("/items/{skuId}")
    CartView removeItem(@PathVariable String skuId) {
        CartService.validateSkuId(skuId);
        String buyerId = actorContext.requireBuyer().subjectId();
        return cart.removeItem(buyerId, skuId);
    }

    @DeleteMapping
    CartView clearCart() {
        String buyerId = actorContext.requireBuyer().subjectId();
        return cart.clearCart(buyerId);
    }
}
