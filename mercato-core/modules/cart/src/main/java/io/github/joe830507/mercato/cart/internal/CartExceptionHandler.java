package io.github.joe830507.mercato.cart.internal;

import io.github.joe830507.mercato.cart.api.CartItemUnavailableException;
import io.github.joe830507.mercato.cart.api.CartLimitExceededException;
import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Translates cart-specific domain exceptions into RFC 9457 {@code application/problem+json}
 * payloads matching Mercato's error envelope ({@code code}, {@code correlationId}, {@code details}).
 */
@RestControllerAdvice(assignableTypes = CartController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
class CartExceptionHandler {

    private static final String TYPE_PREFIX = "https://mercato.dev/problems/";
    private static final String CORRELATION_ID_MDC_KEY = "correlation_id";

    private final ActorContext actorContext;

    CartExceptionHandler(ActorContext actorContext) {
        this.actorContext = Objects.requireNonNull(actorContext, "actorContext must not be null");
    }

    @ExceptionHandler(CartLimitExceededException.class)
    ResponseEntity<ProblemDetail> handleCartLimitExceeded(CartLimitExceededException ex) {
        ProblemDetail problem = problemOf(
                HttpStatus.CONFLICT,
                "CART_LIMIT_EXCEEDED",
                "Cart Limit Exceeded",
                ex.getMessage(),
                Map.of(
                        "skuId", ex.getSkuId(),
                        "limitType", ex.getLimitType().name(),
                        "limit", ex.getLimit(),
                        "attempted", ex.getAttempted()
                )
        );
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    @ExceptionHandler(CartItemUnavailableException.class)
    ResponseEntity<ProblemDetail> handleItemUnavailable(CartItemUnavailableException ex) {
        ProblemDetail problem = problemOf(
                HttpStatus.CONFLICT,
                "ITEM_UNAVAILABLE",
                "Item Unavailable",
                ex.getMessage(),
                Map.of("unavailableSkuIds", ex.getUnavailableSkuIds())
        );
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    private ProblemDetail problemOf(
            HttpStatus status,
            String code,
            String title,
            String detail,
            Map<String, Object> details
    ) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(title);
        problem.setType(URI.create(TYPE_PREFIX + code.toLowerCase(Locale.ROOT).replace('_', '-')));
        problem.setProperty("code", code);
        problem.setProperty("correlationId", resolveCorrelationId());
        problem.setProperty("details", details);
        return problem;
    }

    private String resolveCorrelationId() {
        return actorContext.currentActor()
                .map(AuthenticatedActor::correlationId)
                .orElseGet(() -> {
                    String mdc = MDC.get(CORRELATION_ID_MDC_KEY);
                    return (mdc != null && !mdc.isBlank()) ? mdc : "req_" + UUID.randomUUID();
                });
    }
}
