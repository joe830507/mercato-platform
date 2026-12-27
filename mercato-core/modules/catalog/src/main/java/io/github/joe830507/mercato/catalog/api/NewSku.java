package io.github.joe830507.mercato.catalog.api;

import io.github.joe830507.mercato.libs.eventenvelope.Money;

/** @param specName what tells this SKU apart from its siblings, for example {@code 黑色 / 256GB} */
public record NewSku(String skuId, String sellerId, String specName, Money price) {
}
