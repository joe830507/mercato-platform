package io.github.joe830507.mercato.libs.eventenvelope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class EventEnvelopeTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    record SampleOrderCreated(
            String orderId,
            String checkoutId,
            String sellerId,
            Money totalAmount
    ) {
    }

    @Test
    void uuidV7GeneratorProducesValidRfc9562MonotonicIdsEvenUnderFixedClock() {
        Instant fixedTime = Instant.parse("2026-12-26T13:45:12.345Z");
        Clock fixedClock = Clock.fixed(fixedTime, ZoneOffset.UTC);
        UuidV7Generator generator = new UuidV7Generator(fixedClock);

        List<UUID> generated = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            UUID id = generator.generate();
            assertThat(id.version()).isEqualTo(7);
            assertThat(id.variant()).isEqualTo(2);
            assertThat(UuidV7Generator.extractTimestampMillis(id)).isEqualTo(fixedTime.toEpochMilli());
            generated.add(id);
        }

        // Lexicographical string order of UUIDv7 matches generation order
        for (int i = 1; i < generated.size(); i++) {
            assertThat(generated.get(i).toString())
                    .isGreaterThan(generated.get(i - 1).toString());
        }
    }

    @Test
    void moneyEnforcesCurrencyAndMinorUnitInvariants() {
        Money a = Money.twd(128000L);
        Money b = Money.of(32000L, "TWD");

        assertThat(a.add(b)).isEqualTo(new Money(160000L, "TWD"));
        assertThat(a.subtract(b)).isEqualTo(new Money(96000L, "TWD"));
        assertThat(Money.twd(-100L).isNegative()).isTrue();

        assertThatThrownBy(() -> new Money(100L, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Money(100L, " "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Money(100L, "twd"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> a.add(Money.of(100L, "USD")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Currency mismatch");
    }

    @Test
    void jackson3RoundTripPreservesAllCloudEventsFieldsAndIsoUtcTimestamp() {
        Instant occurredAt = Instant.parse("2026-12-26T13:45:12.345Z");
        UuidV7Generator generator = new UuidV7Generator(Clock.fixed(occurredAt, ZoneOffset.UTC));
        UUID eventId = generator.generate();

        SampleOrderCreated payload = new SampleOrderCreated(
                "ord_019403f08a1b70008123",
                "chk_019403f08a1b70007001",
                "sel_self_operated",
                Money.twd(128000L)
        );

        EventEnvelope<SampleOrderCreated> envelope = EventEnvelope.<SampleOrderCreated>builder()
                .eventId(eventId)
                .eventType("mercato.order.created")
                .schemaVersion(1)
                .source("mercato/ordering")
                .occurredAt(occurredAt)
                .aggregateType("order")
                .aggregateId("ord_019403f08a1b70008123")
                .aggregateVersion(2L)
                .checkoutId("chk_019403f08a1b70007001")
                .sellerId("sel_self_operated")
                .idempotencyKey("ord_019403f08a1b70008123:v2:created")
                .correlationId("req_9f2a4c1d8b3e4a70")
                .causationId("cmd_checkout_77c12a")
                .traceparent("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
                .data(payload)
                .build();

        assertThat(envelope.specversion()).isEqualTo("1.0");
        assertThat(envelope.datacontenttype()).isEqualTo("application/json");
        assertThat(envelope.partitionKey()).isEqualTo("chk_019403f08a1b70007001");

        String json = objectMapper.writeValueAsString(envelope);

        JsonNode tree = objectMapper.readTree(json);
        assertThat(tree.get("specversion").asString()).isEqualTo("1.0");
        assertThat(tree.get("eventId").asString()).isEqualTo(eventId.toString());
        assertThat(tree.get("occurredAt").asString()).isEqualTo("2026-12-26T13:45:12.345Z");
        assertThat(tree.get("checkoutId").asString()).isEqualTo("chk_019403f08a1b70007001");
        assertThat(tree.get("sellerId").asString()).isEqualTo("sel_self_operated");
        assertThat(tree.get("aggregateVersion").asLong()).isEqualTo(2L);
        assertThat(tree.get("traceparent").asString())
                .isEqualTo("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        assertThat(tree.get("partitionKey").asString()).isEqualTo("chk_019403f08a1b70007001");

        EventEnvelope<SampleOrderCreated> roundTripped = objectMapper.readValue(
                json,
                new TypeReference<EventEnvelope<SampleOrderCreated>>() {}
        );
        assertThat(roundTripped).isEqualTo(envelope);
    }

    @Test
    void builderDefaultsPartitionKeyToAggregateIdWhenCheckoutIdAbsent() {
        Instant now = Instant.parse("2026-12-26T13:45:12.345Z");
        EventEnvelope<String> envelope = EventEnvelope.<String>builder()
                .eventId(new UuidV7Generator(Clock.fixed(now, ZoneOffset.UTC)).generate())
                .eventType("mercato.catalog.updated")
                .source("mercato/catalog")
                .occurredAt(now)
                .aggregateType("product")
                .aggregateId("prd_001")
                .aggregateVersion(1L)
                .idempotencyKey("prd_001:v1:updated")
                .correlationId("req_1")
                .data("ok")
                .build();

        assertThat(envelope.partitionKey()).isEqualTo("prd_001");
        assertThat(envelope.checkoutId()).isNull();
    }
}
