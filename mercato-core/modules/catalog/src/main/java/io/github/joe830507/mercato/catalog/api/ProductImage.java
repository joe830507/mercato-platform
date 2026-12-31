package io.github.joe830507.mercato.catalog.api;

/** @param primary exactly one image of a product is, unless it has none at all */
public record ProductImage(String url, boolean primary) {
}
