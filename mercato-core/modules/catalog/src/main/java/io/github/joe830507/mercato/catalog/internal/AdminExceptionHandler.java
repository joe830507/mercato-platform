package io.github.joe830507.mercato.catalog.internal;

import io.github.joe830507.mercato.libs.observability.CorrelationId;
import java.net.URI;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Turns rejections of the catalog's admin API into problem details. Ahead of the IAM module's advice, which
 * would take them for unexpected errors; everything else, malformed input included, is left to that one.
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
class AdminExceptionHandler {

    @ExceptionHandler(AdminRejectedException.class)
    ResponseEntity<ProblemDetail> rejected(AdminRejectedException ex) {
        String code = ex.code();
        boolean conflict = ex.status() == HttpStatus.CONFLICT;
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(ex.status(), ex.getMessage());
        problem.setTitle(conflict ? title(code) : ex.status().getReasonPhrase());
        problem.setType(URI.create("https://mercato.dev/problems/" + code.toLowerCase(Locale.ROOT).replace('_', '-')));
        problem.setProperty("code", code);
        problem.setProperty("correlationId", CorrelationId.current());
        problem.setProperty("details", ex.currentVersion() == null
                ? Map.of()
                : Map.of("currentVersion", ex.currentVersion()));
        return ResponseEntity.status(ex.status()).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem);
    }

    /** {@code CATEGORY_HAS_PRODUCTS} becomes "Category Has Products". */
    private static String title(String code) {
        return Arrays.stream(code.split("_"))
                .map(word -> word.charAt(0) + word.substring(1).toLowerCase(Locale.ROOT))
                .collect(Collectors.joining(" "));
    }
}
