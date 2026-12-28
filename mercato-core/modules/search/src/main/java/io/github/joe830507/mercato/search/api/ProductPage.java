package io.github.joe830507.mercato.search.api;

import java.util.List;

/** @param nextCursor {@code null} on the last page */
public record ProductPage(List<ProductHit> items, String nextCursor) {
}
