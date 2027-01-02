package io.github.joe830507.mercato.libs.eventenvelope;

/**
 * Standard event topic names per docs/mercato.md Section 7.
 * Used in-process during P0a and mapped directly to Kafka topics in P2.
 */
public final class EventTopics {

    public static final String CATALOG_EVENTS_V1 = "mercato.catalog.events.v1";
    public static final String ORDER_EVENTS_V1 = "mercato.order.events.v1";
    public static final String PAYMENT_EVENTS_V1 = "mercato.payment.events.v1";
    public static final String PAYMENT_COMMANDS_V1 = "mercato.payment.commands.v1";
    public static final String BEHAVIOR_EVENTS_V1 = "mercato.behavior.events.v1";

    private EventTopics() {
    }
}
