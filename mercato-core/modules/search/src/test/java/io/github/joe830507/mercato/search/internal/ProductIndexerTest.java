package io.github.joe830507.mercato.search.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.libs.outbox.OutboxEvent;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ProductIndexerTest extends SearchTestBase {

    /** Listed, repriced, delisted, listed again under another name. */
    private static List<ProductSnapshot> history(String id) {
        return List.of(
                product(id, 1, ProductStatus.ACTIVE, "舊名", List.of("cat"), T0, sku("a", 100)),
                product(id, 2, ProductStatus.ACTIVE, "舊名", List.of("cat"), T0, sku("a", 200)),
                product(id, 3, ProductStatus.INACTIVE, "舊名", List.of("cat"), T0, sku("a", 200)),
                product(id, 4, ProductStatus.ACTIVE, "新名", List.of("cat"), T0, sku("a", 300)));
    }

    @Test
    void everyOrderOfArrivalEndsWithTheLatestVersion() {
        List<List<Integer>> orders = permutations(List.of(0, 1, 2, 3));
        assertThat(orders).hasSize(24);
        for (List<Integer> order : orders) {
            String id = "prd_" + order.stream().map(String::valueOf).reduce("", String::concat);
            List<OutboxEvent> events = history(id).stream().map(SearchTestBase::event).toList();

            order.forEach(i -> publish(events.get(i)));
            order.forEach(i -> publish(events.get(i)));

            assertThat(version(id)).as("order %s", order).isEqualTo(4);
        }
        assertThat(find("新名")).hasSize(24);
        assertThat(find("舊名")).isEmpty();
    }

    @Test
    void lateEventDoesNotBringADelistedProductBack() {
        List<ProductSnapshot> history = history("prd_1");

        publish(event(history.get(2)));
        publish(event(history.get(0)));
        publish(event(history.get(1)));

        assertThat(find(null)).isEmpty();
        assertThat(version("prd_1")).isEqualTo(3);
    }

    @Test
    void repeatedDeliveryIsAppliedOnce() {
        OutboxEvent event = event(history("prd_1").getFirst());
        publish(event);
        // A second application would restore the row.
        JDBC.sql("TRUNCATE mercato_search.product_index").update();

        publish(event);
        publish(event);

        assertThat(find(null)).isEmpty();
    }

    @Test
    void failedEventLeavesNoTraceAndCanBeRetried() {
        OutboxEvent valid = event(history("prd_1").getFirst());
        OutboxEvent broken = withPayload(valid, "{\"data\": {\"productId\": \"prd_1\"}}");

        assertThatThrownBy(() -> publish(broken)).isInstanceOf(RuntimeException.class);
        assertThat(find(null)).isEmpty();

        publish(valid);
        assertThat(find(null)).containsExactly("prd_1");
    }

    @Test
    void ignoresOtherEventTypesButNotUnknownVersionsOfItsOwn() {
        OutboxEvent event = event(history("prd_1").getFirst());

        publish(withType(event, "mercato.category.changed", 1));
        assertThat(find(null)).isEmpty();
        assertThatThrownBy(() -> publish(withType(event, event.eventType(), 2)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static long version(String productId) {
        return JDBC.sql("SELECT version FROM mercato_search.product_index WHERE product_id = ?")
                .param(productId).query(Long.class).single();
    }

    private static OutboxEvent withPayload(OutboxEvent e, String payload) {
        return copy(e, e.eventType(), e.schemaVersion(), payload);
    }

    private static OutboxEvent withType(OutboxEvent e, String type, int schemaVersion) {
        return copy(e, type, schemaVersion, e.payload());
    }

    private static OutboxEvent copy(OutboxEvent e, String type, int schemaVersion, String payload) {
        return new OutboxEvent(e.sequenceId(), e.eventId(), e.aggregateType(), e.aggregateId(), e.partitionKey(),
                e.aggregateVersion(), type, schemaVersion, e.topic(), e.idempotencyKey(), e.correlationId(),
                e.causationId(), e.traceparent(), payload, e.status(), e.retryCount(), e.nextRetryAt(),
                e.lastError(), e.occurredAt(), e.publishedAt(), e.createdAt());
    }

    private static List<List<Integer>> permutations(List<Integer> items) {
        if (items.isEmpty()) {
            return List.of(List.of());
        }
        List<List<Integer>> result = new ArrayList<>();
        for (Integer first : items) {
            List<Integer> rest = items.stream().filter(i -> !i.equals(first)).toList();
            for (List<Integer> tail : permutations(rest)) {
                List<Integer> order = new ArrayList<>(List.of(first));
                order.addAll(tail);
                result.add(order);
            }
        }
        return result;
    }
}
