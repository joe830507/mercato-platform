package io.github.joe830507.mercato.search.internal;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import io.github.joe830507.mercato.libs.outbox.OutboxProperties;
import io.github.joe830507.mercato.libs.outbox.OutboxRelay;
import io.github.joe830507.mercato.libs.outbox.OutboxReplayService;
import io.github.joe830507.mercato.libs.outbox.OutboxWriter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** What the relay does with events the index consumer cannot apply, with the default five retries. */
class ProductIndexerFailureTest extends SearchTestBase {

    private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

    private final NamedParameterJdbcTemplate jdbcTemplate = new NamedParameterJdbcTemplate(DATA_SOURCE);
    private final OutboxProperties properties = new OutboxProperties();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final OutboxWriter writer = new OutboxWriter(jdbcTemplate, JSON, CLOCK, properties);
    private final OutboxRelay relay =
            new OutboxRelay(jdbcTemplate, TRANSACTIONS, publisher, CLOCK, meters, properties);
    private final OutboxReplayService replay =
            new OutboxReplayService(jdbcTemplate, TRANSACTIONS, CLOCK, properties);

    @BeforeEach
    void emptyOutbox() {
        JDBC.sql("TRUNCATE mercato_outbox.outbox_events, mercato_outbox.outbox_partitions, mercato_outbox.processed_events")
                .update();
    }

    /** Each value is an SQL expression that breaks the stored event. */
    @ParameterizedTest
    @ValueSource(strings = {
        "payload = 'null'",
        "payload = '{}'",
        "payload = '[]'",
        "payload = '\"text\"'",
        "payload = payload - 'data'",
        "payload = payload - 'eventId'",
        "payload = jsonb_set(payload, '{data}', 'null')",
        "payload = jsonb_set(payload, '{data}', '\"text\"')",
        "payload = payload #- '{data,productId}'",
        "payload = payload #- '{data,version}'",
        "payload = payload #- '{data,status}'",
        "payload = payload #- '{data,categoryPath}'",
        "payload = payload #- '{data,title}'",
        "payload = payload #- '{data,listedAt}'",
        "payload = payload #- '{data,skus}'",
        "payload = payload #- '{data,skus,0,priceMinor}'",
        "payload = payload #- '{data,skus,0,specName}'",
        "payload = payload #- '{data,skus,0,currency}'",
        "payload = jsonb_set(payload, '{data,skus,0}', 'null')",
        "payload = jsonb_set(payload, '{data,categoryPath}', '[]')",
        "payload = jsonb_set(payload, '{data,status}', '\"UNKNOWN\"')",
        "payload = jsonb_set(payload, '{data,version}', '\"x\"')",
        "payload = jsonb_set(payload, '{data,version}', '7')",
        "payload = jsonb_set(payload, '{data,productId}', '\"prd_other\"')",
        "payload = jsonb_set(payload, '{data,title}', to_jsonb(repeat('x', 201)))",
        "payload = jsonb_set(payload, '{data,description}', to_jsonb(repeat('x', 10001)))",
        "payload = jsonb_set(payload, '{data,skus,0,skuId}', to_jsonb(repeat('x', 65)))",
        "payload = jsonb_set(payload, '{data,skus,0,sellerId}', to_jsonb(repeat('x', 65)))",
        "payload = jsonb_set(payload, '{data,skus,0,specName}', to_jsonb(repeat('x', 201)))",
        "payload = jsonb_set(payload, '{data,skus,0,currency}', to_jsonb(repeat('x', 4)))",
        "payload = jsonb_set(jsonb_set(payload, '{data,categoryId}', to_jsonb(repeat('x', 65))),"
                + " '{data,categoryPath}', jsonb_build_array(repeat('x', 65)))",
        "payload = jsonb_set(payload, '{data,categoryPath,0}', to_jsonb(repeat('x', 65)))",
        "schema_version = 2"
    })
    void invalidEventFailsAtOnceAndCanBeReplayedOnceCorrected(String corruption) {
        UUID broken = write(product("prd_a", "耳機", sku("黑", 100)));
        UUID next = write(product("prd_a", 2, "耳機二代"));
        UUID other = write(product("prd_b", "喇叭", sku("黑", 100)));
        String payload = JDBC.sql("SELECT payload FROM mercato_outbox.outbox_events WHERE event_id = ?")
                .param(broken).query(String.class).single();
        JDBC.sql("UPDATE mercato_outbox.outbox_events SET " + corruption + " WHERE event_id = ?")
                .param(broken).update();

        relay.pollOnce();

        assertState(broken, "FAILED", 0);
        assertState(next, "PENDING", 0);
        assertState(other, "PUBLISHED", 0);
        assertThat(meters.get(OutboxRelay.FAILED_METRIC_NAME).counter().count()).isEqualTo(1);
        assertThat(processed(broken)).isFalse();
        assertThat(find(null)).containsExactly("prd_b");

        JDBC.sql("UPDATE mercato_outbox.outbox_events SET payload = ?::jsonb, schema_version = 1 WHERE event_id = ?")
                .param(payload).param(broken).update();
        replay.replay(broken);
        relay.pollOnce();

        assertState(broken, "PUBLISHED", 0);
        assertState(next, "PUBLISHED", 0);
        assertThat(find("二代")).containsExactly("prd_a");
    }

    @Test
    void databaseFailureIsRetried() {
        UUID event = write(product("prd_a", "耳機", sku("黑", 100)));
        JDBC.sql("ALTER TABLE mercato_search.product_index RENAME TO unavailable").update();
        try {
            relay.pollOnce();
        } finally {
            JDBC.sql("ALTER TABLE mercato_search.unavailable RENAME TO product_index").update();
        }

        assertState(event, "PENDING", 1);
        assertThat(processed(event)).isFalse();
        assertThat(meters.get(OutboxRelay.FAILED_METRIC_NAME).counter().count()).isZero();

        JDBC.sql("UPDATE mercato_outbox.outbox_events SET next_retry_at = ?")
                .param(T0.atOffset(ZoneOffset.UTC)).update();
        JDBC.sql("UPDATE mercato_outbox.outbox_partitions SET next_retry_at = ?")
                .param(T0.atOffset(ZoneOffset.UTC)).update();
        relay.pollOnce();
        assertState(event, "PUBLISHED", 1);
        assertThat(find("耳機")).containsExactly("prd_a");
    }

    @Test
    void outdatedVersionIsNotAnError() {
        index(product("prd_a", 2, "新名"));
        UUID outdated = write(product("prd_a", "舊名", sku("黑", 100)));

        relay.pollOnce();

        assertState(outdated, "PUBLISHED", 0);
        assertThat(find("新名")).containsExactly("prd_a");
    }

    /** The specification has subscribers of an event topic skip types that do not concern them. */
    @Test
    void otherEventTypesAreSkipped() {
        UUID event = write(product("prd_a", "耳機", sku("黑", 100)));
        JDBC.sql("UPDATE mercato_outbox.outbox_events SET event_type = 'mercato.category.renamed', payload = '{}'")
                .update();

        relay.pollOnce();

        assertState(event, "PUBLISHED", 0);
        assertThat(processed(event)).isFalse();
        assertThat(find(null)).isEmpty();
    }

    private static ProductSnapshot product(String id, long version, String title) {
        ProductSnapshot first = product(id, title, sku("黑", 100));
        return product(id, version, first.status(), title, first.categoryPath(), T0, sku("黑", 100));
    }

    private UUID write(ProductSnapshot product) {
        return new TransactionTemplate(TRANSACTIONS).execute(tx ->
                writer.write(EventTopics.CATALOG_EVENTS_V1, envelope(product)).eventId());
    }

    private static void assertState(UUID eventId, String status, int retryCount) {
        assertThat(JDBC.sql("SELECT status, retry_count FROM mercato_outbox.outbox_events WHERE event_id = ?")
                .param(eventId).query().singleRow())
                .isEqualTo(Map.of("status", status, "retry_count", retryCount));
    }

    private static boolean processed(UUID eventId) {
        return JDBC.sql("SELECT EXISTS (SELECT 1 FROM mercato_outbox.processed_events WHERE event_id = ?)")
                .param(eventId).query(Boolean.class).single();
    }
}
