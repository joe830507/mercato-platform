package io.github.joe830507.mercato.search.api;

/** Public API of the search module. Results follow the catalog's events, so they lag slightly behind it. */
public interface SearchModuleApi {

    /**
     * Finds listed products. Following {@link ProductPage#nextCursor()} returns every match exactly
     * once as long as the matching products do not change in the meantime.
     *
     * @throws InvalidSearchException if a condition or the cursor is invalid
     * @throws SearchUnavailableException if stock cannot be read
     */
    ProductPage search(ProductQuery query);

    /**
     * Rewrites the whole index from the catalog, category names first, repairing wrong, missing and leftover
     * entries.
     * Searches and event processing continue meanwhile, and an interrupted run can simply be repeated.
     *
     * @return number of products written
     */
    long rebuildIndex();
}
