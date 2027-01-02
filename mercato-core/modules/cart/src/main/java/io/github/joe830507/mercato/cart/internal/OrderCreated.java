package io.github.joe830507.mercato.cart.internal;

import java.util.List;

/**
 * The fields the cart reads from {@code mercato.order.created} (docs/design/cart.md, section 5.3). Cart and
 * ordering share only this contract, no code.
 */
record OrderCreated(String customerId, List<Item> items) {

    static final String TOPIC = "mercato.order.events.v1";
    static final String EVENT_TYPE = "mercato.order.created";
    static final int SCHEMA_VERSION = 1;

    /** One SKU the order bought. */
    record Item(String skuId, int quantity) {
    }
}
