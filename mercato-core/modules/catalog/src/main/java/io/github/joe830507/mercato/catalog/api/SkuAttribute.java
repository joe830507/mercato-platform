package io.github.joe830507.mercato.catalog.api;

/** One specification of a SKU, for example {@code 顏色} and {@code 黑}. */
public record SkuAttribute(String name, String value) {
}
