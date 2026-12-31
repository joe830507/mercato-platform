package io.github.joe830507.mercato.search.internal;

import io.github.joe830507.mercato.libs.observability.CorrelationId;
import io.github.joe830507.mercato.search.api.ProductPage;
import io.github.joe830507.mercato.search.api.ProductQuery;
import io.github.joe830507.mercato.search.api.ProductSort;
import io.github.joe830507.mercato.search.api.SearchModuleApi;
import io.github.joe830507.mercato.search.api.SearchUnavailableException;
import java.net.URI;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Public buyer-facing search. Invalid input is answered by the application-wide exception handler. */
@RestController
@RequestMapping("/api/v1/search")
class SearchController {

    private static final Logger log = LoggerFactory.getLogger(SearchController.class);

    private final SearchModuleApi search;

    SearchController(SearchModuleApi search) {
        this.search = search;
    }

    @GetMapping("/products")
    ProductPage products(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String categoryId,
            @RequestParam(required = false) String brand,
            @RequestParam(required = false) Long minPriceMinor,
            @RequestParam(required = false) Long maxPriceMinor,
            @RequestParam(defaultValue = "RELEVANCE") ProductSort sort,
            @RequestParam(defaultValue = "" + ProductQuery.DEFAULT_SIZE) int size,
            @RequestParam(required = false) String cursor) {
        return search.search(new ProductQuery(
                keyword, categoryId, brand, minPriceMinor, maxPriceMinor, sort, size, blankToNull(cursor)));
    }

    /** The application-wide handler cannot know this module's exceptions. */
    @ExceptionHandler(SearchUnavailableException.class)
    ResponseEntity<ProblemDetail> unavailable(SearchUnavailableException ex) {
        String correlationId = CorrelationId.current();
        log.error("Search unavailable (correlation_id={})", correlationId, ex);
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
        problem.setType(URI.create("https://mercato.dev/problems/service-unavailable"));
        problem.setTitle("Service Unavailable");
        problem.setProperty("code", "SERVICE_UNAVAILABLE");
        problem.setProperty("correlationId", correlationId);
        problem.setProperty("details", Map.of());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
