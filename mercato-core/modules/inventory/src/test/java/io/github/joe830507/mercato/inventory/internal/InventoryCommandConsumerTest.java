package io.github.joe830507.mercato.inventory.internal;

import static io.github.joe830507.mercato.inventory.api.InventoryCommandType.CANCEL_RESTOCK;
import static io.github.joe830507.mercato.inventory.api.InventoryCommandType.COMMIT;
import static io.github.joe830507.mercato.inventory.api.InventoryCommandType.RELEASE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.joe830507.mercato.inventory.api.InventoryCommand;
import io.github.joe830507.mercato.inventory.api.InventoryCommandType;
import io.github.joe830507.mercato.inventory.api.ReservationStatus;
import io.github.joe830507.mercato.inventory.api.ReserveResult;
import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.github.joe830507.mercato.libs.outbox.InProcessEventPublisher;
import io.github.joe830507.mercato.libs.outbox.InboxGuard;
import io.github.joe830507.mercato.libs.outbox.OutboxEvent;
import io.github.joe830507.mercato.libs.outbox.OutboxProperties;
import io.github.joe830507.mercato.libs.outbox.OutboxRelay;
import io.github.joe830507.mercato.libs.outbox.OutboxWriter;
import io.micrometer.core.instrument.Counter;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/** Commands travel through the real Outbox, relay and Inbox; the test stands in for Ordering. */
class InventoryCommandConsumerTest extends InventoryTestBase {

    private static final NamedParameterJdbcTemplate NAMED_JDBC = new NamedParameterJdbcTemplate(DATA_SOURCE);
    private static final TransactionTemplate TX = new TransactionTemplate(TRANSACTIONS);

    private final AtomicReference<Instant> now = new AtomicReference<>(NOW);
    private final Clock clock = ((InstantSource) now::get).withZone(ZoneOffset.UTC);
    private final OutboxProperties properties = new OutboxProperties();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final OutboxWriter outbox = new OutboxWriter(NAMED_JDBC, objectMapper, clock, properties);
    private final InProcessEventPublisher publisher = new InProcessEventPublisher(TRANSACTIONS, NAMED_JDBC);
    private final InventoryCommandConsumer consumer = new InventoryCommandConsumer(
            publisher, new InboxGuard(NAMED_JDBC, clock, properties), inventory, objectMapper, inventoryMetrics);
    private final OutboxRelay relay = relay(() -> { });

    @BeforeAll
    static void migrateOutbox() {
        Flyway.configure()
                .dataSource(DATA_SOURCE)
                .schemas("mercato_outbox")
                .locations("classpath:db/migration/outbox")
                .load()
                .migrate();
    }

    @BeforeEach
    void emptyOutbox() {
        JDBC.sql("TRUNCATE mercato_outbox.outbox_events, mercato_outbox.outbox_partitions, mercato_outbox.processed_events").update();
    }

    @ParameterizedTest
    @EnumSource(InventoryCommandType.class)
    void eachCommandIsApplied(InventoryCommandType type) {
        consumer.subscribe();
        String sku = newSku("a", 5);
        String checkoutId = reserved(line(sku, 2));

        OutboxEvent event = send(type, checkoutId);
        relay.pollOnce();

        assertPublished(event);
        assertThat(inboxCount(event)).isEqualTo(1);
        switch (type) {
            case COMMIT -> assertState(checkoutId, ReservationStatus.COMMITTED, sku, 3, 0);
            case RELEASE -> assertState(checkoutId, ReservationStatus.RELEASED, sku, 5, 0);
            case CANCEL_RESTOCK -> assertState(checkoutId, ReservationStatus.CANCELLED_RESTOCKED, sku, 5, 0);
        }
    }

    /** The names are a cross-language contract; renaming a constant must not change them. */
    @Test
    void eventTypesAreStable() {
        assertThat(InventoryCommandType.values()).extracting(InventoryCommandType::eventType).containsExactly(
                "mercato.inventory.commit_reservation",
                "mercato.inventory.release_reservation",
                "mercato.inventory.cancel_restock");
        assertThat(InventoryCommandType.TOPIC).isEqualTo("mercato.inventory.commands.v1");
        assertThat(objectMapper.writeValueAsString(new InventoryCommand("chk_1")))
                .isEqualTo("{\"checkoutId\":\"chk_1\"}");
    }

    /** Scenario A, inventory part: CancelRestock is delivered first and everything is sent twice. */
    @Test
    void overtakenAndResentCommandsConverge() {
        consumer.subscribe();
        String sku = newSku("a", 5);
        String checkoutId = reserved(line(sku, 2));

        List<OutboxEvent> events = List.of(
                send(CANCEL_RESTOCK, checkoutId),
                send(COMMIT, checkoutId),
                send(CANCEL_RESTOCK, checkoutId),
                send(COMMIT, checkoutId));
        relay.pollOnce();

        assertThat(events).allSatisfy(this::assertPublished);
        assertState(checkoutId, ReservationStatus.CANCELLED_RESTOCKED, sku, 5, 0);
    }

    @Test
    void releaseDeliveredBeforeTheReservationClosesTheCheckout() {
        consumer.subscribe();
        String sku = newSku("a", 5);
        String checkoutId = newId("chk");

        assertPublishedAfterPoll(send(RELEASE, checkoutId));

        assertThat(inventory.reserve(checkoutId, DEADLINE, List.of(line(sku, 1))).outcome())
                .isEqualTo(ReserveResult.Outcome.CHECKOUT_CLOSED);
        assertStock(sku, 5, 0);
    }

    @Test
    void sameEventDeliveredConcurrentlyTakesEffectOnce() throws Exception {
        consumer.subscribe();
        String sku = newSku("a", 5);
        String checkoutId = reserved(line(sku, 2));
        OutboxEvent event = send(COMMIT, checkoutId);

        runTogether(Collections.<Callable<Void>>nCopies(20, () -> {
            publisher.publish(event);
            return null;
        }));

        assertThat(inboxCount(event)).isEqualTo(1);
        assertState(checkoutId, ReservationStatus.COMMITTED, sku, 3, 0);
    }

    @Test
    void failureBeforeConsumerCommitRollsBackInboxAndStockTogether() {
        AtomicBoolean crash = new AtomicBoolean(true);
        publisher.subscribe(InventoryCommandType.TOPIC, event -> {
            consumer.accept(event);
            if (crash.get()) {
                throw new IllegalStateException("crash before the consumer commits");
            }
        });
        String sku = newSku("a", 5);
        String checkoutId = reserved(line(sku, 2));
        OutboxEvent event = send(COMMIT, checkoutId);

        relay.pollOnce();

        assertThat(outboxRow(event)).containsEntry("status", "PENDING").containsEntry("retry_count", 1);
        assertThat(inboxCount(event)).isZero();
        assertState(checkoutId, ReservationStatus.HELD, sku, 3, 2);

        crash.set(false);
        advanceClock();
        assertPublishedAfterPoll(event);
        assertThat(inboxCount(event)).isEqualTo(1);
        assertState(checkoutId, ReservationStatus.COMMITTED, sku, 3, 0);
    }

    @Test
    void crashAfterConsumerCommitRedeliversWithoutASecondEffect() {
        consumer.subscribe();
        String sku = newSku("a", 5);
        String checkoutId = reserved(line(sku, 2));
        OutboxEvent event = send(CANCEL_RESTOCK, checkoutId);
        OutboxRelay crashing = relay(() -> {
            throw new IllegalStateException("crash before the event is marked published");
        });

        assertThatThrownBy(crashing::pollOnce).hasMessageContaining("crash before the event is marked");
        assertThat(outboxRow(event)).containsEntry("status", "PENDING").containsEntry("retry_count", 0);
        assertState(checkoutId, ReservationStatus.CANCELLED_RESTOCKED, sku, 5, 0);

        advanceClock();
        assertPublishedAfterPoll(event);
        assertThat(inboxCount(event)).isEqualTo(1);
        assertState(checkoutId, ReservationStatus.CANCELLED_RESTOCKED, sku, 5, 0);
    }

    @Test
    void senderRollbackSendsNothing() {
        consumer.subscribe();
        String sku = newSku("a", 5);
        String checkoutId = reserved(line(sku, 2));

        TX.executeWithoutResult(tx -> {
            outbox.write(InventoryCommandType.TOPIC, envelope(COMMIT, checkoutId).build());
            tx.setRollbackOnly();
        });

        assertThat(relay.pollOnce()).isZero();
        assertState(checkoutId, ReservationStatus.HELD, sku, 3, 2);
    }

    /** Several relays, random command orders, random crashes on both sides of the consumer commit. */
    @RepeatedTest(3)
    void concurrentRelaysWithRandomCrashesConverge() throws Exception {
        String a = newSku("a", 1_000);
        String b = newSku("b", 1_000);
        Random random = new Random(42);
        List<String> cancelled = new ArrayList<>();
        List<String> committed = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            String checkoutId = reserved(line(b, 1), line(a, 2));
            List<InventoryCommandType> commands = new ArrayList<>(List.of(COMMIT, COMMIT));
            if (i % 2 == 0) {
                commands.addAll(List.of(CANCEL_RESTOCK, CANCEL_RESTOCK));
                Collections.shuffle(commands, random);
                cancelled.add(checkoutId);
            } else {
                commands.add(RELEASE); // Late: always behind a Commit, as in scenario C.
                committed.add(checkoutId);
            }
            commands.forEach(type -> send(type, checkoutId));
        }
        AtomicInteger deliveries = new AtomicInteger();
        publisher.subscribe(InventoryCommandType.TOPIC, event -> {
            consumer.accept(event);
            if (deliveries.incrementAndGet() % 7 == 0) {
                throw new IllegalStateException("crash before the consumer commits");
            }
        });
        AtomicInteger publications = new AtomicInteger();
        OutboxRelay crashing = relay(() -> {
            if (publications.incrementAndGet() % 5 == 0) {
                throw new IllegalStateException("crash before the event is marked published");
            }
        });

        for (int round = 0; round < 100 && unpublished() > 0; round++) {
            runTogether(Collections.<Callable<Void>>nCopies(4, () -> {
                try {
                    crashing.pollOnce();
                } catch (IllegalStateException crash) {
                    // This relay instance died; the next round restarts it.
                }
                return null;
            }));
            advanceClock();
        }

        assertThat(unpublished()).isZero();
        assertThat(cancelled).allSatisfy(id -> assertThat(inventory.findReservationStatus(id))
                .contains(ReservationStatus.CANCELLED_RESTOCKED));
        assertThat(committed).allSatisfy(id -> assertThat(inventory.findReservationStatus(id))
                .contains(ReservationStatus.COMMITTED));
        assertStock(a, 1_000 - 2 * committed.size(), 0);
        assertStock(b, 1_000 - committed.size(), 0);
    }

    @Test
    void commitAfterReleaseIsReportedAndDoesNotHoldBackLaterCommands() {
        consumer.subscribe();
        String sku = newSku("a", 5);
        String checkoutId = reserved(line(sku, 2));
        inventory.release(checkoutId);

        OutboxEvent commit = send(COMMIT, checkoutId);
        List<ILoggingEvent> errors = errorsLoggedDuring(relay::pollOnce);

        assertRejected(commit, checkoutId, "REJECTED", errors);
        assertState(checkoutId, ReservationStatus.RELEASED, sku, 5, 0);

        assertPublishedAfterPoll(send(CANCEL_RESTOCK, checkoutId));
        assertState(checkoutId, ReservationStatus.CANCELLED_RESTOCKED, sku, 5, 0);
        assertThat(rejections()).isEqualTo(1);
    }

    @Test
    void restockOverTheLimitFailsAtOnceAndSucceedsWhenReplayedLater() {
        consumer.subscribe();
        String sku = newSku("a", 5);
        String checkoutId = reserved(line(sku, 5));
        inventory.commit(checkoutId);
        fill(sku, 9_999_998);

        OutboxEvent event = send(CANCEL_RESTOCK, checkoutId);
        relay.pollOnce();

        assertFailed(event, "stock limit");
        assertState(checkoutId, ReservationStatus.COMMITTED, sku, 9_999_998, 0);

        adjust(sku, -10);
        publisher.publish(event);
        assertState(checkoutId, ReservationStatus.CANCELLED_RESTOCKED, sku, 9_999_993, 0);
    }

    @Test
    void ledgerCarriesTheCorrelationIdOfTheCommand() {
        consumer.subscribe();
        String sku = newSku("a", 5);
        String checkoutId = reserved(line(sku, 2));

        assertPublishedAfterPoll(write(envelope(COMMIT, checkoutId).correlationId("req_from_order").build()));

        assertThat(JDBC.sql("""
                        SELECT correlation_id FROM mercato_inventory.stock_movement
                         WHERE checkout_id = ? AND movement_type = 'COMMIT'
                        """)
                .param(checkoutId)
                .query(String.class)
                .single()).isEqualTo("req_from_order");
    }

    @Test
    void commitWithoutReservationIsReported() {
        consumer.subscribe();
        String checkoutId = newId("chk");

        OutboxEvent commit = send(COMMIT, checkoutId);
        List<ILoggingEvent> errors = errorsLoggedDuring(relay::pollOnce);

        assertRejected(commit, checkoutId, "NOT_FOUND", errors);
        assertThat(inventory.findReservationStatus(checkoutId)).isEmpty();
    }

    @Test
    void commandsBreakingTheContractFailLoudly() {
        consumer.subscribe();
        String sku = newSku("a", 5);
        String checkoutId = reserved(line(sku, 2));

        OutboxEvent wrongPartition = write(envelope(COMMIT, checkoutId).partitionKey(newId("other")).build());
        OutboxEvent newerSchema = write(envelope(COMMIT, checkoutId)
                .partitionKey(newId("v2")).schemaVersion(2).build());
        OutboxEvent unknownType = write(envelope(COMMIT, checkoutId)
                .partitionKey(newId("type")).eventType("mercato.inventory.comit").build());
        OutboxEvent noCheckoutId = write(EventEnvelope.<Map<String, String>>builder()
                .eventId(UUID.randomUUID())
                .eventType(COMMIT.eventType())
                .source("mercato/test")
                .occurredAt(NOW)
                .aggregateType("order")
                .aggregateId(newId("ord"))
                .idempotencyKey(newId("key"))
                .correlationId("test")
                .data(Map.of())
                .build());
        OutboxEvent jsonNull = write(envelope(COMMIT, checkoutId).partitionKey(newId("null")).build());
        JDBC.sql("UPDATE mercato_outbox.outbox_events SET payload = 'null' WHERE event_id = ?")
                .param(jsonNull.eventId())
                .update();

        relay.pollOnce();

        assertFailed(wrongPartition, "partition key");
        assertFailed(newerSchema, "schema version 2");
        assertFailed(unknownType, "unknown command type");
        assertFailed(noCheckoutId, "malformed payload");
        assertFailed(jsonNull, "malformed payload");
        assertThat(rejections()).isZero();
        assertState(checkoutId, ReservationStatus.HELD, sku, 3, 2);
    }

    private OutboxRelay relay(Runnable beforeMarkPublished) {
        return new OutboxRelay(NAMED_JDBC, TRANSACTIONS, publisher, clock, metrics, properties) {
            @Override
            protected void beforeMarkPublished(OutboxEvent event) {
                beforeMarkPublished.run();
            }
        };
    }

    private static EventEnvelope.Builder<InventoryCommand> envelope(InventoryCommandType type, String checkoutId) {
        return EventEnvelope.<InventoryCommand>builder()
                .eventId(UUID.randomUUID())
                .eventType(type.eventType())
                .schemaVersion(InventoryCommandType.SCHEMA_VERSION)
                .source("mercato/ordering")
                .occurredAt(NOW)
                .aggregateType("order")
                .aggregateId(newId("ord"))
                .checkoutId(checkoutId)
                .idempotencyKey(newId("key"))
                .correlationId("test")
                .data(new InventoryCommand(checkoutId));
    }

    private OutboxEvent send(InventoryCommandType type, String checkoutId) {
        return write(envelope(type, checkoutId).build());
    }

    private OutboxEvent write(EventEnvelope<?> envelope) {
        return TX.execute(tx -> outbox.write(InventoryCommandType.TOPIC, envelope));
    }

    private void advanceClock() {
        now.updateAndGet(instant -> instant.plus(Duration.ofMinutes(5)));
    }

    private void assertPublishedAfterPoll(OutboxEvent event) {
        relay.pollOnce();
        assertPublished(event);
    }

    private void assertPublished(OutboxEvent event) {
        assertThat(outboxRow(event)).containsEntry("status", "PUBLISHED");
    }

    /** Processed on the first delivery, with one ERROR and one metric increment to alert on. */
    private void assertRejected(
            OutboxEvent event, String checkoutId, String outcome, List<ILoggingEvent> errors) {
        assertThat(outboxRow(event)).containsEntry("status", "PUBLISHED").containsEntry("retry_count", 0);
        assertThat(inboxCount(event)).isEqualTo(1);
        assertThat(rejections()).isEqualTo(1);
        assertThat(metrics.get(InventoryMetrics.REJECTED_METRIC_NAME)
                .tag("outcome", outcome.toLowerCase(Locale.ROOT)).counter().count()).isEqualTo(1);
        assertThat(errors).singleElement().satisfies(error -> assertThat(error.getFormattedMessage())
                .contains(checkoutId, outcome, event.eventId().toString()));
    }

    private double rejections() {
        return metrics.get(InventoryMetrics.REJECTED_METRIC_NAME).counters().stream().mapToDouble(Counter::count).sum();
    }

    private static List<ILoggingEvent> errorsLoggedDuring(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(InventoryCommandConsumer.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list.stream().filter(event -> event.getLevel() == Level.ERROR).toList();
    }

    /** FAILED on the first delivery: no automatic retry was spent, and nothing was recorded. */
    private void assertFailed(OutboxEvent event, String reason) {
        assertThat(outboxRow(event)).containsEntry("status", "FAILED").containsEntry("retry_count", 0);
        assertThat(outboxRow(event).get("last_error")).asString().contains(reason);
        assertThat(inboxCount(event)).isZero();
        assertThat(metrics.get(OutboxRelay.FAILED_METRIC_NAME).tag("topic", InventoryCommandType.TOPIC).counter().count()).isPositive();
    }

    private void assertState(String checkoutId, ReservationStatus status, String sku, int available, int reserved) {
        assertThat(inventory.findReservationStatus(checkoutId)).contains(status);
        assertStock(sku, available, reserved);
    }

    private static Map<String, Object> outboxRow(OutboxEvent event) {
        return JDBC.sql("SELECT status, retry_count, last_error FROM mercato_outbox.outbox_events WHERE event_id = ?")
                .param(event.eventId())
                .query()
                .singleRow();
    }

    private static int unpublished() {
        return JDBC.sql("SELECT COUNT(*) FROM mercato_outbox.outbox_events WHERE status <> 'PUBLISHED'")
                .query(Integer.class)
                .single();
    }

    private static int inboxCount(OutboxEvent event) {
        return JDBC.sql("SELECT COUNT(*) FROM mercato_outbox.processed_events WHERE event_id = ?")
                .param(event.eventId())
                .query(Integer.class)
                .single();
    }
}
