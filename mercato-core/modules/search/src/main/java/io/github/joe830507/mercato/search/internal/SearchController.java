package io.github.joe830507.mercato.search.internal;

import io.github.joe830507.mercato.search.api.ProductPage;
import io.github.joe830507.mercato.search.api.ProductQuery;
import io.github.joe830507.mercato.search.api.ProductSort;
import io.github.joe830507.mercato.search.api.SearchModuleApi;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Public buyer-facing search. Invalid input is answered by the application-wide exception handler. */
@RestController
@RequestMapping("/api/v1/search")
class SearchController {

    private final SearchModuleApi search;

    SearchController(SearchModuleApi search) {
        this.search = search;
    }

    @GetMapping("/products")
    ProductPage products(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String categoryId,
            @RequestParam(required = false) Long minPriceMinor,
            @RequestParam(required = false) Long maxPriceMinor,
            @RequestParam(defaultValue = "RELEVANCE") ProductSort sort,
            @RequestParam(defaultValue = "" + ProductQuery.DEFAULT_SIZE) int size,
            @RequestParam(required = false) String cursor) {
        return search.search(new ProductQuery(
                keyword, blankToNull(categoryId), minPriceMinor, maxPriceMinor, sort, size, blankToNull(cursor)));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
