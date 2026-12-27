package io.github.joe830507.mercato.libs.observability;

/**
 * Standard observability attribute names for correlating requests and traces across modules.
 */
public final class ObservabilityConstants {

    public static final String ORDER_ID = "order_id";
    public static final String CHECKOUT_ID = "checkout_id";
    public static final String TRACEPARENT_HEADER = "traceparent";

    private ObservabilityConstants() {
    }
}
