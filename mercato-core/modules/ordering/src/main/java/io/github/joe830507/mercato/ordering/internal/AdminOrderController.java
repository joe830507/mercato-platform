package io.github.joe830507.mercato.ordering.internal;

import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderQueryRepository.BuyerOrderFilter;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/orders")
@PreAuthorize("hasAuthority('" + Permissions.ORDER_READ + "')")
class AdminOrderController {
    private final ActorContext actors;
    private final AdminOrderQueries queries;

    AdminOrderController(ActorContext actors, AdminOrderQueries queries) {
        this.actors = actors;
        this.queries = queries;
    }

    @GetMapping
    ResponseEntity<AdminOrderQueries.Page> list(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String orderNo,
            @RequestParam(required = false) String createdFrom,
            @RequestParam(required = false) String createdTo,
            @RequestParam(required = false) String size,
            @RequestParam(required = false) String cursor
    ) {
        actors.requirePermission(Permissions.ORDER_READ);
        Instant from = parseTime("createdFrom", createdFrom);
        Instant to = parseTime("createdTo", createdTo);
        if (from != null && to != null && from.isAfter(to)) {
            throw BuyerOrderProblem.invalid("createdFrom", "INVALID_RANGE", "createdFrom must not exceed createdTo");
        }
        var filter = new BuyerOrderFilter(OrderInput.parseStatus(status), OrderInput.validateOrderNo(orderNo));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(queries.list(filter, from, to, OrderInput.parseSize(size), cursor));
    }

    @GetMapping("/{orderId}")
    ResponseEntity<AdminOrderQueries.Detail> detail(@PathVariable String orderId) {
        actors.requirePermission(Permissions.ORDER_READ);
        OrderInput.validateId(orderId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(queries.detail(orderId));
    }

    private static Instant parseTime(String field, String value) {
        if (value == null) {
            return null;
        }
        try {
            OffsetDateTime parsed = OffsetDateTime.parse(value);
            if (parsed.getYear() < 1 || parsed.getYear() > 9999) {
                throw BuyerOrderProblem.invalid(field, "INVALID_FORMAT", "Expected a year from 0001 to 9999");
            }
            return parsed.toInstant().truncatedTo(ChronoUnit.MICROS);
        } catch (DateTimeParseException ex) {
            throw BuyerOrderProblem.invalid(field, "INVALID_FORMAT", "Expected a date-time with an offset");
        }
    }
}
