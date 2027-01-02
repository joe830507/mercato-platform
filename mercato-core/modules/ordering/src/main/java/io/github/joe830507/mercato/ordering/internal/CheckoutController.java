package io.github.joe830507.mercato.ordering.internal;

import com.fasterxml.jackson.annotation.JsonCreator;
import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.libs.observability.CorrelationId;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@EnableConfigurationProperties({CheckoutLimits.class, CheckoutPolicy.class})
class CheckoutController {
    private final CheckoutService service;
    private final CheckoutLimits limits;
    private final ActorContext actor;

    CheckoutController(CheckoutService service, CheckoutLimits limits, ActorContext actor) {
        this.service = service;
        this.limits = limits;
        this.actor = actor;
    }

    // Spring MVC may log a decoded request object at debug level. Never expose the raw tree there.
    record Body(JsonNode value) {
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        Body {}

        @Override public String toString() { return "CheckoutBody[redacted]"; }
    }

    @PostMapping("/api/v1/checkouts")
    @PreAuthorize("hasAuthority('" + Permissions.CHECKOUT_OWN_CREATE + "')")
    ResponseEntity<?> checkout(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                               @RequestBody Body body) {
        String buyer = actor.requirePermission(Permissions.CHECKOUT_OWN_CREATE).subjectId();
        return response(service.checkout(CheckoutInput.parse(buyer, key, body.value(), limits), CorrelationId.current()));
    }

    @ExceptionHandler(CheckoutInput.Invalid.class)
    ResponseEntity<?> invalid(CheckoutInput.Invalid invalid) {
        var error = Map.of("field", invalid.field, "code", invalid.code, "reason", invalid.getMessage());
        return response(new CheckoutResult(400, "INVALID_REQUEST", Map.of("errors", List.of(error))));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<?> malformed() {
        return response(new CheckoutResult(400, "INVALID_REQUEST", Map.of()));
    }

    private ResponseEntity<?> response(CheckoutResult result) {
        var response = ResponseEntity.status(result.status()).cacheControl(CacheControl.noStore());
        if (result.status() == 201) {
            return response.body(result.body());
        }
        if (result == CheckoutResult.BUSY || result == CheckoutResult.LIMITED) {
            response.header("Retry-After", result == CheckoutResult.BUSY ? "1" : "60");
        }
        String code = result.code();
        HttpStatus status = HttpStatus.valueOf(result.status());
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, switch (code) {
            case "ITEM_UNAVAILABLE" -> "One or more items are unavailable";
            case "PRICE_CHANGED" -> "One or more prices have changed";
            case "OUT_OF_STOCK" -> "Insufficient stock";
            case "CHECKOUT_IN_PROGRESS" -> "Checkout is still in progress";
            case "IDEMPOTENCY_KEY_CONFLICT" -> "Key already used with different content";
            default -> status.getReasonPhrase();
        });
        problem.setType(URI.create("https://mercato.dev/problems/" + code.toLowerCase(Locale.ROOT).replace('_', '-')));
        problem.setProperty("code", code);
        problem.setProperty("correlationId", CorrelationId.current());
        problem.setProperty("details", result.body());
        return response.contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem);
    }
}
