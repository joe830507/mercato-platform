package io.github.joe830507.mercato.search.internal;

import io.github.joe830507.mercato.search.api.InvalidSearchException;
import io.github.joe830507.mercato.search.api.ProductPage;
import io.github.joe830507.mercato.search.api.ProductQuery;
import io.github.joe830507.mercato.search.api.ProductSort;
import io.github.joe830507.mercato.search.api.SearchModuleApi;
import io.github.joe830507.mercato.libs.observability.CorrelationId;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** Public buyer-facing search. */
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

    @ExceptionHandler
    ProblemDetail invalidSearch(InvalidSearchException ex) {
        return badRequest(ex.getMessage());
    }

    @ExceptionHandler
    ProblemDetail malformedParameter(MethodArgumentTypeMismatchException ex) {
        return badRequest(ex.getName() + " is malformed");
    }

    private static ProblemDetail badRequest(String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, detail);
        problem.setProperty("code", "INVALID_REQUEST");
        problem.setProperty("correlationId", CorrelationId.current());
        return problem;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
