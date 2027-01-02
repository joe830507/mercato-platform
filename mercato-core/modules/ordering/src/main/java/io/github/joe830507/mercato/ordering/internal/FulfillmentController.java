package io.github.joe830507.mercato.ordering.internal;

import com.fasterxml.jackson.annotation.JsonCreator;
import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.api.Permissions;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
class FulfillmentController {
    private static final String ADMIN = "/api/v1/admin/orders/{orderId}";
    private static final String SHIP = "hasAuthority('" + Permissions.ORDER_SHIP + "')";
    private final ActorContext actors;
    private final OrderFulfillment fulfillment;

    FulfillmentController(ActorContext actors, OrderFulfillment fulfillment) {
        this.actors = actors;
        this.fulfillment = fulfillment;
    }

    @PostMapping(ADMIN + "/accept")
    @PreAuthorize(SHIP)
    ResponseEntity<OrderFulfillment.State> accept(@PathVariable String orderId) {
        var staff = actors.requirePermission(Permissions.ORDER_SHIP);
        OrderInput.validateId(orderId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(fulfillment.execute(staff,
                OrderTransitionRequest.accept(orderId, staff.subjectId(), staff.correlationId())));
    }

    // Spring MVC may log the decoded body at DEBUG, including unrecognized fields.
    record ShipmentBody(JsonNode value) {
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        ShipmentBody {}

        @Override
        public String toString() {
            return "ShipmentBody[redacted]";
        }
    }

    @PostMapping(ADMIN + "/ship")
    @PreAuthorize(SHIP)
    ResponseEntity<OrderFulfillment.State> ship(@PathVariable String orderId, @RequestBody ShipmentBody body) {
        var staff = actors.requirePermission(Permissions.ORDER_SHIP);
        OrderInput.validateId(orderId);
        String carrier = shipmentField(body.value(), "carrier");
        String tracking = shipmentField(body.value(), "trackingNumber");
        if (!tracking.matches("[A-Za-z0-9-]+")) {
            throw BuyerOrderProblem.invalid("trackingNumber", "INVALID_FORMAT", "Expected letters, digits or hyphens");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(fulfillment.execute(staff,
                OrderTransitionRequest.ship(orderId, staff.subjectId(), carrier, tracking, staff.correlationId())));
    }

    private static String shipmentField(JsonNode body, String field) {
        JsonNode node = body.path(field);
        if (!node.isString() || node.asString().isBlank()) {
            throw BuyerOrderProblem.invalid(field, "REQUIRED", "A non-empty string is required");
        }
        String value = node.asString().strip();
        if (value.codePointCount(0, value.length()) > 50 || node.asString().codePoints().anyMatch(Character::isISOControl)) {
            throw BuyerOrderProblem.invalid(field, "INVALID_FORMAT", "Expected 1 to 50 non-control characters");
        }
        return value;
    }

    @PostMapping(ADMIN + "/deliver")
    @PreAuthorize(SHIP)
    ResponseEntity<OrderFulfillment.State> deliver(@PathVariable String orderId) {
        var staff = actors.requirePermission(Permissions.ORDER_SHIP);
        OrderInput.validateId(orderId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(fulfillment.execute(staff,
                OrderTransitionRequest.deliver(orderId, staff.subjectId(), staff.correlationId())));
    }

    @PostMapping("/api/v1/orders/{orderId}/confirm-receipt")
    @PreAuthorize("hasAuthority('" + Permissions.ORDER_OWN_CONFIRM_RECEIPT + "')")
    ResponseEntity<OrderFulfillment.State> confirm(@PathVariable String orderId) {
        var buyer = actors.requirePermission(Permissions.ORDER_OWN_CONFIRM_RECEIPT);
        OrderInput.validateId(orderId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(fulfillment.execute(buyer,
                OrderTransitionRequest.confirmReceipt(orderId, buyer.subjectId(), buyer.correlationId())));
    }
}
