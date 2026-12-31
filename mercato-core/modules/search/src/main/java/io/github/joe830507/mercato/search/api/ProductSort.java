package io.github.joe830507.mercato.search.api;

/** Price orders use the lowest price among the listed SKUs. Remaining ties are broken by product ID, ascending. */
public enum ProductSort {
    /**
     * Title equal to the keyword, then titles containing every term, then matches by title, brand and category
     * names together, then matches that need a SKU value; newest first within each. Without a keyword this is the same as {@link #NEWEST}.
     */
    RELEVANCE,
    /** Most recently listed first; listing a product again counts. */
    NEWEST,
    PRICE_ASC,
    PRICE_DESC
}
