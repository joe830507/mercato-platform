package io.github.joe830507.mercato.libs.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

/**
 * Comprehensive PostgreSQL 18.7 Testcontainers integration suite for P0a Item 2
 * (Transactional Outbox, Idempotent Inbox, partition_key ordering, multi-instance SKIP LOCKED,
 * Scenario 9 crash recovery, exact retry/backoff/FAILED alerting, and manual replay).
 */
@Testcontainers
class OutboxInboxIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    private static PGSimpleDataSource dataSource;
    private static JdbcTemplate jdbcTemplate;
    private static NamedParameterJdbcTemplate namedJdbcTemplate;
    private static PlatformTransactionManager txManager;
    private static TransactionTemplate txTemplate;
    private static TransactionTemplate requiresNewTx;
    private static ObjectMapper objectMapper;

    private static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
    private static final String SPAN_ID = "b7ad6b7169203331";

    private MutableClock clock;
    private UuidV7Generator uuidGenerator;
    private OutboxProperties properties;
    private SimpleMeterRegistry meterRegistry;
    private OutboxWriter outboxWriter;
    private InboxGuard inboxGuard;
    private OutboxReplayService replayService;

    @BeforeAll
    static void initDatabase() {
        dataSource = new PGSimpleDataSource();
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUser(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());

        Flyway.configure()
                .dataSource(dataSource)
                .schemas("mercato_outbox")
                .defaultSchema("mercato_outbox")
                .createSchemas(true)
                .locations("classpath:db/migration/outbox")
                .validateMigrationNaming(true)
                .load()
                .migrate();

        jdbcTemplate = new JdbcTemplate(dataSource);
        namedJdbcTemplate = new NamedParameterJdbcTemplate(dataSource);
        txManager = new DataSourceTransactionManager(dataSource);
        txTemplate = new TransactionTemplate(txManager);
        requiresNewTx = new TransactionTemplate(txManager);
        requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        objectMapper = new ObjectMapper();

        // Auxiliary test tables to verify transactional atomicity & consumer side effects
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS mercato_outbox.test_business_records (
                    id VARCHAR(64) PRIMARY KEY,
                    note VARCHAR(255) NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS mercato_outbox.test_consumer_effects (
                    id BIGSERIAL PRIMARY KEY,
                    event_id UUID NOT NULL,
                    consumer_group VARCHAR(128) NOT NULL
                )
                """);
    }

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("TRUNCATE TABLE mercato_outbox.outbox_events RESTART IDENTITY");
        jdbcTemplate.execute("TRUNCATE TABLE mercato_outbox.outbox_partitions");
        jdbcTemplate.execute("TRUNCATE TABLE mercato_outbox.processed_events");
        jdbcTemplate.execute("TRUNCATE TABLE mercato_outbox.test_business_records");
        jdbcTemplate.execute("TRUNCATE TABLE mercato_outbox.test_consumer_effects RESTART IDENTITY");

        clock = new MutableClock(Instant.parse("2026-12-27T10:00:00Z"));
        uuidGenerator = new UuidV7Generator(clock);
        properties = new OutboxProperties();
        properties.setMaxAutoRetries(5);
        properties.setInitialBackoff(Duration.ofSeconds(10));
        properties.setMaxBackoff(Duration.ofMinutes(5));
        properties.setBackoffMultiplier(2.0);
        meterRegistry = new SimpleMeterRegistry();

        outboxWriter = new OutboxWriter(namedJdbcTemplate, objectMapper, clock, properties);
        inboxGuard = new InboxGuard(namedJdbcTemplate, clock, properties);
        replayService = new OutboxReplayService(namedJdbcTemplate, txManager, clock, properties);
    }

    @Test
    void outboxWriteCommitsAndRollsBackAtomicallyWithBusinessWrite() {
        EventEnvelope<Map<String, String>> rolledBackEvent = sampleEnvelope(
                "order", "ord_rollback", "chk_rollback", 1L, "mercato.order.created"
        );

        assertThatThrownBy(() -> txTemplate.executeWithoutResult(status -> {
            jdbcTemplate.update(
                    "INSERT INTO mercato_outbox.test_business_records (id, note) VALUES (?, ?)",
                    "ord_rollback", "should-rollback"
            );
            outboxWriter.write(EventTopics.ORDER_EVENTS_V1, rolledBackEvent);
            throw new IllegalStateException("Simulated business failure before commit");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(countBusinessRecords("ord_rollback")).isZero();
        assertThat(countOutboxRows()).isZero();

        EventEnvelope<Map<String, String>> committedEvent = sampleEnvelope(
                "order", "ord_commit", "chk_commit", 1L, "mercato.order.created"
        );
        txTemplate.executeWithoutResult(status -> {
            jdbcTemplate.update(
                    "INSERT INTO mercato_outbox.test_business_records (id, note) VALUES (?, ?)",
                    "ord_commit", "committed"
            );
            outboxWriter.write(EventTopics.ORDER_EVENTS_V1, committedEvent);
        });

        assertThat(countBusinessRecords("ord_commit")).isEqualTo(1);
        assertThat(countOutboxRows()).isEqualTo(1);

        // Guard: writing outside an active transaction fails loudly
        assertThatThrownBy(() -> outboxWriter.write(EventTopics.ORDER_EVENTS_V1, rolledBackEvent))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void postPublishCrashRedeliversAndInboxEnsuresExactlyOnceSideEffect() {
        EventEnvelope<Map<String, String>> envelope = sampleEnvelope(
                "payment", "pay_001", "chk_crash", 1L, "mercato.payment.confirmed"
        );
        OutboxEvent stored = writeInTx(EventTopics.PAYMENT_EVENTS_V1, envelope);

        AtomicBoolean crashOnFirstCommit = new AtomicBoolean(true);
        AtomicInteger publishInvocations = new AtomicInteger(0);

        InProcessEventPublisher publisher = new InProcessEventPublisher(txManager, namedJdbcTemplate);
        publisher.subscribe(EventTopics.PAYMENT_EVENTS_V1, event -> {
            publishInvocations.incrementAndGet();
            // Consumer participates in the REQUIRES_NEW transaction opened by InProcessEventPublisher
            inboxGuard.executeOnce("ordering-consumer", event, () ->
                    recordConsumerEffect(event.eventId(), "ordering-consumer")
            );
        });

        OutboxRelay crashableRelay = new OutboxRelay(
                namedJdbcTemplate, txManager, publisher, clock, meterRegistry, properties
        ) {
            @Override
            protected void beforeMarkPublished(OutboxEvent event) {
                if (crashOnFirstCommit.compareAndSet(true, false)) {
                    throw new IllegalStateException("Simulated crash after publish and before marking PUBLISHED");
                }
            }
        };

        // Attempt 1: publish succeeds and consumer commits, then relay crashes before committing PUBLISHED
        assertThatThrownBy(crashableRelay::pollOnce)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Simulated crash");

        OutboxEvent afterCrash = loadEvent(stored.eventId());
        assertThat(afterCrash.status()).isEqualTo(OutboxStatus.PENDING);
        assertThat(afterCrash.retryCount()).isZero();
        assertThat(countConsumerEffects(stored.eventId(), "ordering-consumer")).isEqualTo(1);

        // Before lease expires, relay does not re-claim the in-flight partition
        assertThat(crashableRelay.pollOnce()).isZero();

        // Advance clock past leaseDuration -> relay re-claims expired lease and redelivers;
        // InboxGuard skips duplicate side effect
        clock.advance(properties.getLeaseDuration().plusSeconds(1));
        int processed = crashableRelay.pollOnce();
        assertThat(processed).isEqualTo(1);
        assertThat(publishInvocations.get()).isEqualTo(2);

        OutboxEvent converged = loadEvent(stored.eventId());
        assertThat(converged.status()).isEqualTo(OutboxStatus.PUBLISHED);
        assertThat(converged.publishedAt()).isEqualTo(clock.instant());
        assertThat(countConsumerEffects(stored.eventId(), "ordering-consumer")).isEqualTo(1);
    }

    @Test
    void inboxGuardIsIdempotentSequentiallyConcurrentlyAndRollsBackOnFailure() throws Exception {
        UUID eventId = uuidGenerator.generate();

        // Guard: calling outside active tx fails loudly
        assertThatThrownBy(() -> inboxGuard.executeOnce("inventory-consumer", eventId, "mercato.order.created", () -> {}))
                .isInstanceOf(IllegalTransactionStateException.class);

        // 1. Consumer failure rolls back both side effect and processed_events marker
        assertThatThrownBy(() -> txTemplate.executeWithoutResult(status ->
                inboxGuard.executeOnce("inventory-consumer", eventId, "mercato.order.created", () -> {
                    recordConsumerEffect(eventId, "inventory-consumer");
                    throw new RuntimeException("Consumer DB failure before commit");
                })
        )).isInstanceOf(RuntimeException.class);

        assertThat(countConsumerEffects(eventId, "inventory-consumer")).isZero();
        assertThat(countProcessedEvents("inventory-consumer", eventId)).isZero();

        // 2. Concurrent duplicate deliveries across 8 threads execute side effect exactly once
        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger executedCount = new AtomicInteger(0);

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    return Boolean.TRUE.equals(txTemplate.execute(status ->
                            inboxGuard.executeOnce("inventory-consumer", eventId, "mercato.order.created", () -> {
                                executedCount.incrementAndGet();
                                recordConsumerEffect(eventId, "inventory-consumer");
                            })
                    ));
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            long trueReturns = 0;
            for (Future<Boolean> f : futures) {
                if (f.get(10, TimeUnit.SECONDS)) {
                    trueReturns++;
                }
            }
            assertThat(trueReturns).isEqualTo(1);
        }

        assertThat(executedCount.get()).isEqualTo(1);
        assertThat(countConsumerEffects(eventId, "inventory-consumer")).isEqualTo(1);

        // 3. Sequential redelivery is a no-op
        Boolean reExecuted = txTemplate.execute(status ->
                inboxGuard.executeOnce("inventory-consumer", eventId, "mercato.order.created", () ->
                        recordConsumerEffect(eventId, "inventory-consumer")
                )
        );
        assertThat(reExecuted).isFalse();
        assertThat(countConsumerEffects(eventId, "inventory-consumer")).isEqualTo(1);

        // 4. Independent consumer group can still process the same event_id
        Boolean otherGroupExecuted = txTemplate.execute(status ->
                inboxGuard.executeOnce("analytics-consumer", eventId, "mercato.order.created", () ->
                        recordConsumerEffect(eventId, "analytics-consumer")
                )
        );
        assertThat(otherGroupExecuted).isTrue();
        assertThat(countConsumerEffects(eventId, "analytics-consumer")).isEqualTo(1);
    }

    @Test
    void synchronousRequiredConsumerRollbackDoesNotPoisonOutboxRelayTransaction() {
        EventEnvelope<Map<String, String>> envelope = sampleEnvelope(
                "order", "ord_req_tx", "chk_req_tx", 1L, "mercato.order.created"
        );
        OutboxEvent stored = writeInTx(EventTopics.ORDER_EVENTS_V1, envelope);

        AtomicBoolean shouldFailConsumer = new AtomicBoolean(true);
        AtomicInteger consumerInvocations = new AtomicInteger(0);

        // Explicit PROPAGATION_REQUIRED template simulating a standard @Transactional consumer bean
        TransactionTemplate requiredTx = new TransactionTemplate(txManager);
        requiredTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);

        InProcessEventPublisher publisher = new InProcessEventPublisher(txManager, namedJdbcTemplate);
        publisher.subscribe(EventTopics.ORDER_EVENTS_V1, event -> requiredTx.executeWithoutResult(status -> {
            consumerInvocations.incrementAndGet();
            inboxGuard.executeOnce("required-tx-consumer", event, () -> {
                jdbcTemplate.update(
                        "INSERT INTO mercato_outbox.test_business_records (id, note) VALUES (?, ?)",
                        "ord_req_tx", "applied-by-consumer"
                );
                if (shouldFailConsumer.get()) {
                    throw new RuntimeException("Consumer business validation boom");
                }
            });
        }));

        OutboxRelay relay = new OutboxRelay(
                namedJdbcTemplate, txManager, publisher, clock, meterRegistry, properties
        );

        // 1 initial attempt + 5 auto-retries = 6 total failures.
        // Relay must NOT throw UnexpectedRollbackException and must cleanly commit retry/FAILED state.
        for (int attempt = 1; attempt <= 6; attempt++) {
            assertThat(relay.pollOnce()).isEqualTo(1);
            assertThat(countBusinessRecords("ord_req_tx")).isZero();
            assertThat(countProcessedEvents("required-tx-consumer", stored.eventId())).isZero();

            OutboxEvent row = loadEvent(stored.eventId());
            if (attempt < 6) {
                assertThat(row.status()).isEqualTo(OutboxStatus.PENDING);
                assertThat(row.retryCount()).isEqualTo(attempt);
                assertThat(row.lastError()).contains("Consumer business validation boom");
                clock.set(row.nextRetryAt());
            } else {
                assertThat(row.status()).isEqualTo(OutboxStatus.FAILED);
                assertThat(row.retryCount()).isEqualTo(5);
                assertThat(row.lastError()).contains("Consumer business validation boom");
            }
        }

        assertThat(consumerInvocations.get()).isEqualTo(6);
        assertThat(failedCount()).isEqualTo(1.0);
        // No infinite retry loop once FAILED
        assertThat(relay.pollOnce()).isZero();

        // Consumer recovers; manual replay + relay commits business row, inbox marker, and PUBLISHED status
        shouldFailConsumer.set(false);
        clock.advance(Duration.ofMinutes(1));
        replayService.replay(stored.eventId(), "ops-hank", "consumer bug fixed");

        assertThat(relay.pollOnce()).isEqualTo(1);
        assertThat(loadEvent(stored.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
        assertThat(countBusinessRecords("ord_req_tx")).isEqualTo(1);
        assertThat(countProcessedEvents("required-tx-consumer", stored.eventId())).isEqualTo(1);
    }

    @Test
    void sameTopicPartitionKeyOrderingIsPreservedWithoutBlockingUnrelatedPartitions() {
        // Two events on the same (topic, partition_key) with identical Clock.instant()
        OutboxEvent orderCreated = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_1", "chk_1", 1L, "mercato.order.created")
        );
        OutboxEvent orderPaid = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_1", "chk_1", 2L, "mercato.order.paid")
        );
        OutboxEvent unrelatedEvent = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_2", "chk_2", 1L, "mercato.order.created")
        );

        AtomicBoolean failOrderEventOnce = new AtomicBoolean(true);
        List<UUID> deliveredOrder = new ArrayList<>();

        EventPublisher publisher = event -> {
            if (event.eventId().equals(orderCreated.eventId()) && failOrderEventOnce.compareAndSet(true, false)) {
                throw new RuntimeException("Transient downstream error on ord_1");
            }
            deliveredOrder.add(event.eventId());
        };

        OutboxRelay relay = new OutboxRelay(
                namedJdbcTemplate, txManager, publisher, clock, meterRegistry, properties
        );

        // Poll 1: orderCreated fails (next_retry_at = T + 10s), orderPaid stays blocked by orderCreated,
        // while unrelated chk_2 (ord_2) publishes immediately!
        int processed = relay.pollOnce();
        assertThat(processed).isEqualTo(2); // orderCreated (retry scheduled) + ord_2 (published)
        assertThat(deliveredOrder).containsExactly(unrelatedEvent.eventId());
        assertThat(loadEvent(orderCreated.eventId()).status()).isEqualTo(OutboxStatus.PENDING);
        assertThat(loadEvent(orderCreated.eventId()).retryCount()).isEqualTo(1);
        assertThat(loadEvent(orderCreated.eventId()).nextRetryAt()).isEqualTo(clock.instant().plusSeconds(10));
        assertThat(loadEvent(orderPaid.eventId()).status()).isEqualTo(OutboxStatus.PENDING);
        assertThat(loadEvent(unrelatedEvent.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);

        // Poll before backoff expires: nothing eligible (orderPaid is STILL blocked by orderCreated)
        clock.advance(Duration.ofSeconds(9));
        assertThat(relay.pollOnce()).isZero();
        assertThat(deliveredOrder).containsExactly(unrelatedEvent.eventId());

        // Advance clock to backoff boundary (T + 10s): orderCreated succeeds, then orderPaid immediately unblocks
        clock.advance(Duration.ofSeconds(1));
        assertThat(relay.pollOnce()).isEqualTo(2);
        assertThat(deliveredOrder).containsExactly(
                unrelatedEvent.eventId(),
                orderCreated.eventId(),
                orderPaid.eventId()
        );
        assertThat(loadEvent(orderCreated.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
        assertThat(loadEvent(orderPaid.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
    }

    @Test
    void failedEventOnOneTopicDoesNotBlockSamePartitionKeyOnDifferentTopic() {
        // Payment topic event fails and exhausts retries on partition_key = chk_cross
        OutboxEvent paymentEvent = writeInTx(
                EventTopics.PAYMENT_EVENTS_V1,
                sampleEnvelope("payment", "pay_cross", "chk_cross", 1L, "mercato.payment.confirmed")
        );
        // Order topic event shares the exact same partition_key = chk_cross
        OutboxEvent orderEvent = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_cross", "chk_cross", 1L, "mercato.order.created")
        );

        List<UUID> delivered = new ArrayList<>();
        EventPublisher publisher = event -> {
            if (event.topic().equals(EventTopics.PAYMENT_EVENTS_V1)) {
                throw new RuntimeException("Payment topic downstream unavailable");
            }
            delivered.add(event.eventId());
        };

        OutboxRelay relay = new OutboxRelay(
                namedJdbcTemplate, txManager, publisher, clock, meterRegistry, properties
        );

        // First poll: paymentEvent fails (retry 1), orderEvent on different topic publishes immediately!
        assertThat(relay.pollOnce()).isEqualTo(2);
        assertThat(delivered).containsExactly(orderEvent.eventId());
        assertThat(loadEvent(orderEvent.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
        assertThat(loadEvent(paymentEvent.eventId()).status()).isEqualTo(OutboxStatus.PENDING);

        // Drive paymentEvent to FAILED
        for (int attempt = 2; attempt <= 6; attempt++) {
            clock.set(loadEvent(paymentEvent.eventId()).nextRetryAt());
            assertThat(relay.pollOnce()).isEqualTo(1);
        }
        assertThat(loadEvent(paymentEvent.eventId()).status()).isEqualTo(OutboxStatus.FAILED);

        // A newly written order event with the same partition_key = chk_cross still publishes freely!
        OutboxEvent secondOrderEvent = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_cross", "chk_cross", 2L, "mercato.order.updated")
        );
        assertThat(relay.pollOnce()).isEqualTo(1);
        assertThat(loadEvent(secondOrderEvent.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
        assertThat(delivered).containsExactly(orderEvent.eventId(), secondOrderEvent.eventId());
    }

    @Test
    void twoConcurrentRelayInstancesPreservePartitionOrderingAndSkipLockedWithoutDuplication() throws Exception {
        // Part A: Explicit lock-hold barrier proving Relay 2 skips locked chk_1 event 1,
        // does NOT leapfrog to chk_1 event 2, and immediately claims chk_2 event 1.
        OutboxEvent chk1First = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_lock_1", "chk_lock_1", 1L, "mercato.order.created")
        );
        OutboxEvent chk1Second = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_lock_1", "chk_lock_1", 2L, "mercato.order.paid")
        );
        OutboxEvent chk2First = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_lock_2", "chk_lock_2", 1L, "mercato.order.created")
        );

        CountDownLatch relay1EnteredPublish = new CountDownLatch(1);
        CountDownLatch releaseRelay1 = new CountDownLatch(1);
        List<UUID> barrierDelivered = new CopyOnWriteArrayList<>();

        EventPublisher relay1Publisher = event -> {
            barrierDelivered.add(event.eventId());
            if (event.eventId().equals(chk1First.eventId())) {
                relay1EnteredPublish.countDown();
                try {
                    assertThat(releaseRelay1.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(ex);
                }
            }
        };
        EventPublisher relay2Publisher = event -> barrierDelivered.add(event.eventId());

        OutboxRelay relay1 = new OutboxRelay(namedJdbcTemplate, txManager, relay1Publisher, clock, meterRegistry, properties);
        OutboxRelay relay2 = new OutboxRelay(namedJdbcTemplate, txManager, relay2Publisher, clock, meterRegistry, properties);

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Boolean> f1 = pool.submit(relay1::pollSingle);
            assertThat(relay1EnteredPublish.await(5, TimeUnit.SECONDS)).isTrue();

            // While Relay 1 holds FOR UPDATE lock on chk1First, Relay 2 polls once:
            // Must claim chk2First ONLY (not chk1First and not chk1Second!).
            int relay2Processed = relay2.pollOnce();
            assertThat(relay2Processed).isEqualTo(1);
            assertThat(barrierDelivered).containsExactly(chk1First.eventId(), chk2First.eventId());

            releaseRelay1.countDown();
            assertThat(f1.get(5, TimeUnit.SECONDS)).isTrue();

            // Now chk1Second is unblocked
            assertThat(relay2.pollOnce()).isEqualTo(1);
            assertThat(barrierDelivered).containsExactly(
                    chk1First.eventId(), chk2First.eventId(), chk1Second.eventId()
            );
        }

        // Part B: Stress test with 2 independent relay instances racing across 5 partitions x 4 events = 20 events
        jdbcTemplate.execute("TRUNCATE TABLE mercato_outbox.outbox_events RESTART IDENTITY");
        jdbcTemplate.execute("TRUNCATE TABLE mercato_outbox.outbox_partitions");

        int partitions = 5;
        int eventsPerPartition = 4;
        for (int seq = 1; seq <= eventsPerPartition; seq++) {
            for (int p = 1; p <= partitions; p++) {
                writeInTx(
                        EventTopics.ORDER_EVENTS_V1,
                        sampleEnvelope("order", "ord_p" + p + "_v" + seq, "chk_race_" + p, seq, "mercato.order.step")
                );
            }
        }

        Map<String, List<Long>> deliveredVersionsByPartition = new ConcurrentHashMap<>();
        List<UUID> allDeliveredIds = new CopyOnWriteArrayList<>();

        EventPublisher sharedRacePublisher = event -> {
            allDeliveredIds.add(event.eventId());
            deliveredVersionsByPartition
                    .computeIfAbsent(event.partitionKey(), ignored -> new CopyOnWriteArrayList<>())
                    .add(event.aggregateVersion());
        };

        OutboxRelay instanceA = new OutboxRelay(namedJdbcTemplate, txManager, sharedRacePublisher, clock, meterRegistry, properties);
        OutboxRelay instanceB = new OutboxRelay(namedJdbcTemplate, txManager, sharedRacePublisher, clock, meterRegistry, properties);

        CountDownLatch startRace = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> workerA = pool.submit(() -> {
                awaitLatch(startRace);
                while (instanceA.pollSingle()) {
                    // keep draining concurrently
                }
            });
            Future<?> workerB = pool.submit(() -> {
                awaitLatch(startRace);
                while (instanceB.pollSingle()) {
                    // keep draining concurrently
                }
            });
            startRace.countDown();
            workerA.get(15, TimeUnit.SECONDS);
            workerB.get(15, TimeUnit.SECONDS);
        }

        int totalExpected = partitions * eventsPerPartition;
        assertThat(allDeliveredIds).hasSize(totalExpected);
        assertThat(allDeliveredIds).doesNotHaveDuplicates();

        for (int p = 1; p <= partitions; p++) {
            assertThat(deliveredVersionsByPartition.get("chk_race_" + p))
                    .containsExactly(1L, 2L, 3L, 4L);
        }
        assertThat(countPendingOrFailedRows()).isZero();
    }

    @Test
    void fiveTransientFailuresSucceedOnSixthAttempt() {
        OutboxEvent stored = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_flaky", "chk_flaky", 1L, "mercato.order.created")
        );

        AtomicInteger attempts = new AtomicInteger(0);
        EventPublisher flakyPublisher = event -> {
            int attempt = attempts.incrementAndGet();
            if (attempt <= 5) {
                throw new RuntimeException("Transient failure #" + attempt);
            }
        };

        OutboxRelay relay = new OutboxRelay(
                namedJdbcTemplate, txManager, flakyPublisher, clock, meterRegistry, properties
        );

        // Initial attempt (1) + 4 retries (2..5) all fail
        for (int failure = 1; failure <= 5; failure++) {
            assertThat(relay.pollOnce()).isEqualTo(1);
            OutboxEvent row = loadEvent(stored.eventId());
            assertThat(row.status()).isEqualTo(OutboxStatus.PENDING);
            assertThat(row.retryCount()).isEqualTo(failure);
            assertThat(row.nextRetryAt()).isAfter(clock.instant());
            // Advance clock directly to next_retry_at (no Thread.sleep)
            clock.set(row.nextRetryAt());
        }

        // 6th attempt (retry #5) succeeds!
        assertThat(relay.pollOnce()).isEqualTo(1);
        assertThat(attempts.get()).isEqualTo(6);

        OutboxEvent published = loadEvent(stored.eventId());
        assertThat(published.status()).isEqualTo(OutboxStatus.PUBLISHED);
        assertThat(published.retryCount()).isEqualTo(5);
        assertThat(published.lastError()).isNull();
        assertThat(failedCount()).isZero();
    }

    @Test
    void sixFailuresTransitionToFailedEmitAlertBlockPartitionAndReplayUnblocksChain() {
        OutboxEvent firstEvent = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_fail_1", "chk_chain", 1L, "mercato.order.created")
        );
        OutboxEvent secondEvent = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_fail_1", "chk_chain", 2L, "mercato.order.paid")
        );

        Logger relayLogger = (Logger) LoggerFactory.getLogger(OutboxRelay.class);
        ListAppender<ILoggingEvent> logAppender = new ListAppender<>();
        logAppender.start();
        relayLogger.addAppender(logAppender);

        try {
            AtomicBoolean shouldFailFirst = new AtomicBoolean(true);
            List<UUID> deliveredOrder = new ArrayList<>();
            AtomicInteger attemptsOnFirst = new AtomicInteger(0);

            EventPublisher publisher = event -> {
                if (event.eventId().equals(firstEvent.eventId())) {
                    attemptsOnFirst.incrementAndGet();
                    if (shouldFailFirst.get()) {
                        throw new RuntimeException("Permanent downstream failure");
                    }
                }
                requiresNewTx.executeWithoutResult(status ->
                        inboxGuard.executeOnce("chain-consumer", event, () -> {
                            deliveredOrder.add(event.eventId());
                            recordConsumerEffect(event.eventId(), "chain-consumer");
                        })
                );
            };

            OutboxRelay relay = new OutboxRelay(
                    namedJdbcTemplate, txManager, publisher, clock, meterRegistry, properties
            );

            // 1 initial attempt + 5 auto-retries = 6 total attempts
            for (int attempt = 1; attempt <= 6; attempt++) {
                assertThat(relay.pollOnce()).isEqualTo(1);
                OutboxEvent current = loadEvent(firstEvent.eventId());
                if (attempt < 6) {
                    assertThat(current.status()).isEqualTo(OutboxStatus.PENDING);
                    assertThat(current.retryCount()).isEqualTo(attempt);
                    clock.set(current.nextRetryAt());
                }
            }

            assertThat(attemptsOnFirst.get()).isEqualTo(6);

            OutboxEvent failedRow = loadEvent(firstEvent.eventId());
            assertThat(failedRow.status()).isEqualTo(OutboxStatus.FAILED);
            assertThat(failedRow.retryCount()).isEqualTo(5);
            assertThat(failedRow.lastError()).contains("Permanent downstream failure");

            // Metric incremented by 1
            assertThat(failedCount()).isEqualTo(1.0);

            // Structured ERROR log emitted with event_id, partition_key, aggregate_id, last_error
            assertThat(logAppender.list)
                    .anySatisfy(event -> {
                        assertThat(event.getLevel()).isEqualTo(Level.ERROR);
                        String formatted = event.getFormattedMessage();
                        assertThat(formatted)
                                .contains("event_id=" + firstEvent.eventId())
                                .contains("partition_key=chk_chain")
                                .contains("aggregate_id=ord_fail_1")
                                .contains("last_error=")
                                .contains("Permanent downstream failure");
                    });

            // Second event in the same partition_key MUST stay blocked!
            assertThat(relay.pollOnce()).isZero();
            assertThat(loadEvent(secondEvent.eventId()).status()).isEqualTo(OutboxStatus.PENDING);
            assertThat(deliveredOrder).isEmpty();

            // Replay rejects non-FAILED events and unknown IDs loudly
            assertThatThrownBy(() -> replayService.replay(secondEvent.eventId()))
                    .isInstanceOf(OutboxReplayNotAllowedException.class)
                    .hasMessageContaining("PENDING");
            assertThatThrownBy(() -> replayService.replay(UUID.randomUUID()))
                    .isInstanceOf(OutboxEventNotFoundException.class);

            // Replay FAILED event -> resets to PENDING, retry_count = 0, next_retry_at = clock.instant()
            clock.advance(Duration.ofMinutes(2));
            Instant replayTime = clock.instant();
            OutboxEvent replayed = replayService.replay(firstEvent.eventId(), "ops-hank", "downstream recovered");
            assertThat(replayed.status()).isEqualTo(OutboxStatus.PENDING);
            assertThat(replayed.retryCount()).isZero();
            assertThat(replayed.nextRetryAt()).isEqualTo(replayTime);
            assertThat(replayed.lastError()).isNull();

            // Downstream recovers; relay publishes firstEvent then unblocked secondEvent in strict order
            shouldFailFirst.set(false);
            assertThat(relay.pollOnce()).isEqualTo(2);
            assertThat(deliveredOrder).containsExactly(firstEvent.eventId(), secondEvent.eventId());
            assertThat(loadEvent(firstEvent.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
            assertThat(loadEvent(secondEvent.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
            assertThat(countPendingOrFailedRows()).isZero();

            // Replay rejects PUBLISHED events too
            assertThatThrownBy(() -> replayService.replay(firstEvent.eventId()))
                    .isInstanceOf(OutboxReplayNotAllowedException.class)
                    .hasMessageContaining("PUBLISHED");
        } finally {
            relayLogger.detachAppender(logAppender);
        }
    }

    @Test
    void nonFatalErrorAndNulByteErrorMessageTransitionToFailedWithoutBlockingOtherTopics() {
        OutboxEvent errorEvent = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_err", "chk_err", 1L, "mercato.order.created")
        );
        OutboxEvent nulEvent = writeInTx(
                EventTopics.PAYMENT_EVENTS_V1,
                sampleEnvelope("payment", "pay_nul", "chk_nul", 1L, "mercato.payment.confirmed")
        );
        OutboxEvent healthyEvent = writeInTx(
                EventTopics.CATALOG_EVENTS_V1,
                sampleEnvelope("product", "prd_ok", "prd_ok", 1L, "mercato.catalog.updated")
        );

        List<UUID> delivered = new ArrayList<>();
        EventPublisher publisher = event -> {
            if (event.eventId().equals(errorEvent.eventId())) {
                throw new AssertionError("Non-fatal consumer assertion failure");
            }
            if (event.eventId().equals(nulEvent.eventId())) {
                throw new RuntimeException("bad\u0000error\u0000payload");
            }
            delivered.add(event.eventId());
        };

        OutboxRelay relay = new OutboxRelay(
                namedJdbcTemplate, txManager, publisher, clock, meterRegistry, properties
        );

        // Poll 1: errorEvent + nulEvent schedule retry #1, healthyEvent publishes cleanly
        assertThat(relay.pollOnce()).isEqualTo(3);
        assertThat(delivered).containsExactly(healthyEvent.eventId());
        assertThat(loadEvent(healthyEvent.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
        assertThat(loadEvent(errorEvent.eventId()).retryCount()).isEqualTo(1);
        assertThat(loadEvent(nulEvent.eventId()).retryCount()).isEqualTo(1);
        assertThat(loadEvent(nulEvent.eventId()).lastError())
                .isEqualTo("RuntimeException: baderrorpayload")
                .doesNotContain("\u0000");

        // Drive both failing events through remaining 5 attempts -> FAILED
        for (int attempt = 2; attempt <= 6; attempt++) {
            clock.set(loadEvent(errorEvent.eventId()).nextRetryAt());
            assertThat(relay.pollOnce()).isEqualTo(2);
        }

        assertThat(loadEvent(errorEvent.eventId()).status()).isEqualTo(OutboxStatus.FAILED);
        assertThat(loadEvent(errorEvent.eventId()).lastError()).contains("Non-fatal consumer assertion failure");
        assertThat(loadEvent(nulEvent.eventId()).status()).isEqualTo(OutboxStatus.FAILED);
        assertThat(loadEvent(nulEvent.eventId()).lastError())
                .isEqualTo("RuntimeException: baderrorpayload")
                .doesNotContain("\u0000");
        assertThat(failedCount()).isEqualTo(2.0);
    }

    @Test
    void stackOverflowErrorIsHandledAsNonFatalFailureWithoutBlockingOtherTopics() {
        OutboxEvent soeEvent = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_soe", "chk_soe", 1L, "mercato.order.created")
        );
        OutboxEvent healthyEvent = writeInTx(
                EventTopics.CATALOG_EVENTS_V1,
                sampleEnvelope("product", "prd_soe_ok", "prd_soe_ok", 1L, "mercato.catalog.updated")
        );

        List<UUID> delivered = new ArrayList<>();
        EventPublisher publisher = event -> {
            if (event.eventId().equals(soeEvent.eventId())) {
                throw new StackOverflowError("Simulated consumer infinite recursion");
            }
            delivered.add(event.eventId());
        };
        OutboxRelay relay = new OutboxRelay(
                namedJdbcTemplate, txManager, publisher, clock, meterRegistry, properties
        );

        // Poll 1: soeEvent records retry #1 (no rethrow), healthyEvent publishes cleanly
        assertThat(relay.pollOnce()).isEqualTo(2);
        assertThat(delivered).containsExactly(healthyEvent.eventId());
        assertThat(loadEvent(healthyEvent.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
        assertThat(loadEvent(soeEvent.eventId()).status()).isEqualTo(OutboxStatus.PENDING);
        assertThat(loadEvent(soeEvent.eventId()).retryCount()).isEqualTo(1);

        // Drive through remaining 5 retries -> FAILED + mercato_outbox_failed_total incremented
        for (int attempt = 2; attempt <= 6; attempt++) {
            clock.set(loadEvent(soeEvent.eventId()).nextRetryAt());
            assertThat(relay.pollOnce()).isEqualTo(1);
        }
        OutboxEvent failedRow = loadEvent(soeEvent.eventId());
        assertThat(failedRow.status()).isEqualTo(OutboxStatus.FAILED);
        assertThat(failedRow.retryCount()).isEqualTo(5);
        assertThat(failedRow.lastError()).contains("Simulated consumer infinite recursion");
        assertThat(failedCount()).isEqualTo(1.0);
    }

    @Test
    void outOfMemoryErrorRecordsRetryAndFailedProgressBeforeRethrowing() {
        OutboxEvent stored = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_oom", "chk_oom", 1L, "mercato.order.created")
        );

        EventPublisher oomPublisher = event -> {
            throw new OutOfMemoryError("Simulated fatal JVM OOM");
        };
        OutboxRelay relay = new OutboxRelay(
                namedJdbcTemplate, txManager, oomPublisher, clock, meterRegistry, properties
        );

        // 1 initial + 5 retries: each attempt commits retry/FAILED progress AND still rethrows OutOfMemoryError
        for (int attempt = 1; attempt <= 6; attempt++) {
            assertThatThrownBy(relay::pollOnce)
                    .isInstanceOf(OutOfMemoryError.class)
                    .hasMessageContaining("Simulated fatal JVM OOM");

            OutboxEvent row = loadEvent(stored.eventId());
            if (attempt < 6) {
                assertThat(row.status()).isEqualTo(OutboxStatus.PENDING);
                assertThat(row.retryCount()).isEqualTo(attempt);
                assertThat(row.lastError()).contains("Simulated fatal JVM OOM");
                clock.set(row.nextRetryAt());
            } else {
                assertThat(row.status()).isEqualTo(OutboxStatus.FAILED);
                assertThat(row.retryCount()).isEqualTo(5);
                assertThat(row.lastError()).contains("Simulated fatal JVM OOM");
            }
        }

        assertThat(failedCount()).isEqualTo(1.0);
    }

    @Test
    void pendingSequencePartialIndexExistsForHighVolumeClaimQueries() {
        Integer indexCount = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM pg_indexes
                WHERE schemaname = 'mercato_outbox'
                  AND tablename = 'outbox_events'
                  AND indexname = 'idx_outbox_pending_sequence'
                """,
                Integer.class
        );
        assertThat(indexCount).isEqualTo(1);

        Integer activeHeadIndexCount = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM pg_indexes
                WHERE schemaname = 'mercato_outbox'
                  AND tablename = 'outbox_partitions'
                  AND indexname = 'idx_outbox_partitions_active_head'
                """,
                Integer.class
        );
        assertThat(activeHeadIndexCount).isEqualTo(1);
    }

    @Test
    void advisoryLockSerializesConcurrentWritesForSameTopicAndPartitionKey() throws Exception {
        EventEnvelope<Map<String, String>> e1 = sampleEnvelope(
                "order", "ord_adv_1", "chk_adv", 1L, "mercato.order.created"
        );
        EventEnvelope<Map<String, String>> e2 = sampleEnvelope(
                "order", "ord_adv_2", "chk_adv", 2L, "mercato.order.paid"
        );

        CountDownLatch tx1Inserted = new CountDownLatch(1);
        CountDownLatch allowTx1Commit = new CountDownLatch(1);
        CountDownLatch tx2Started = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<OutboxEvent> tx1Future = pool.submit(() -> txTemplate.execute(status -> {
                OutboxEvent written = outboxWriter.write(EventTopics.ORDER_EVENTS_V1, e1);
                tx1Inserted.countDown();
                awaitLatch(allowTx1Commit);
                return written;
            }));

            assertThat(tx1Inserted.await(5, TimeUnit.SECONDS)).isTrue();

            Future<OutboxEvent> tx2Future = pool.submit(() -> {
                tx2Started.countDown();
                return txTemplate.execute(status -> outboxWriter.write(EventTopics.ORDER_EVENTS_V1, e2));
            });

            assertThat(tx2Started.await(5, TimeUnit.SECONDS)).isTrue();

            // Prove Tx2 is genuinely blocked waiting on PostgreSQL advisory lock held by Tx1
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                Integer waitingAdvisoryLocks = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted",
                        Integer.class
                );
                assertThat(waitingAdvisoryLocks).isGreaterThanOrEqualTo(1);
            });
            assertThat(tx2Future.isDone()).isFalse();

            // Release Tx1 -> Tx1 commits first, then Tx2 unblocks, allocates higher sequence_id, and commits
            allowTx1Commit.countDown();
            OutboxEvent written1 = tx1Future.get(10, TimeUnit.SECONDS);
            OutboxEvent written2 = tx2Future.get(10, TimeUnit.SECONDS);

            assertThat(written2.sequenceId()).isGreaterThan(written1.sequenceId());

            List<UUID> delivered = new ArrayList<>();
            OutboxRelay relay = new OutboxRelay(
                    namedJdbcTemplate, txManager, event -> delivered.add(event.eventId()), clock, meterRegistry, properties
            );
            assertThat(relay.pollOnce()).isEqualTo(2);
            assertThat(delivered).containsExactly(written1.eventId(), written2.eventId());
        }
    }

    @Test
    void clockSkewBetweenWritersStillPublishesStrictlyInSequenceIdOrder() {
        Instant baseTime = clock.instant();

        // Instance A has a fast clock (+10s) and writes E1 first
        MutableClock fastClock = new MutableClock(baseTime.plusSeconds(10));
        OutboxWriter fastWriter = new OutboxWriter(namedJdbcTemplate, objectMapper, fastClock, properties);
        EventEnvelope<Map<String, String>> e1Envelope = EventEnvelope.<Map<String, String>>builder()
                .eventId(new UuidV7Generator(fastClock).generate())
                .eventType("mercato.order.created")
                .schemaVersion(1)
                .source("mercato/ordering")
                .occurredAt(fastClock.instant())
                .aggregateType("order")
                .aggregateId("ord_skew_1")
                .aggregateVersion(1L)
                .partitionKey("chk_skew")
                .checkoutId("chk_skew")
                .sellerId("sel_self_operated")
                .idempotencyKey("ord_skew_1:v1")
                .correlationId("req_skew_1")
                .data(Map.of("step", "1"))
                .build();
        OutboxEvent e1 = txTemplate.execute(status -> fastWriter.write(EventTopics.ORDER_EVENTS_V1, e1Envelope));

        // Instance B has a slow clock (-10s) and writes E2 second (earlier occurred_at, higher sequence_id!)
        MutableClock slowClock = new MutableClock(baseTime.minusSeconds(10));
        OutboxWriter slowWriter = new OutboxWriter(namedJdbcTemplate, objectMapper, slowClock, properties);
        EventEnvelope<Map<String, String>> e2Envelope = EventEnvelope.<Map<String, String>>builder()
                .eventId(new UuidV7Generator(slowClock).generate())
                .eventType("mercato.order.paid")
                .schemaVersion(1)
                .source("mercato/ordering")
                .occurredAt(slowClock.instant())
                .aggregateType("order")
                .aggregateId("ord_skew_1")
                .aggregateVersion(2L)
                .partitionKey("chk_skew")
                .checkoutId("chk_skew")
                .sellerId("sel_self_operated")
                .idempotencyKey("ord_skew_1:v2")
                .correlationId("req_skew_2")
                .data(Map.of("step", "2"))
                .build();
        OutboxEvent e2 = txTemplate.execute(status -> slowWriter.write(EventTopics.ORDER_EVENTS_V1, e2Envelope));

        assertThat(e2.occurredAt()).isBefore(e1.occurredAt());
        assertThat(e2.sequenceId()).isGreaterThan(e1.sequenceId());

        // Relay clock at baseTime + 10s makes both eligible; must publish strictly [E1, E2] by sequence_id
        clock.set(baseTime.plusSeconds(10));
        List<UUID> delivered = new ArrayList<>();
        OutboxRelay relay = new OutboxRelay(
                namedJdbcTemplate, txManager, event -> delivered.add(event.eventId()), clock, meterRegistry, properties
        );
        assertThat(relay.pollOnce()).isEqualTo(2);
        assertThat(delivered).containsExactly(e1.eventId(), e2.eventId());
    }

    @Test
    void unsubscribedTopicFailsLoudlyWithAlertAndSchedulerWaitsForApplicationReady() {
        OutboxEvent unsubscribedEvent = writeInTx(
                EventTopics.PAYMENT_EVENTS_V1,
                sampleEnvelope("payment", "pay_nosub", "chk_nosub", 1L, "mercato.payment.confirmed")
        );
        OutboxEvent subscribedEvent = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_sub", "chk_sub", 1L, "mercato.order.created")
        );

        List<UUID> delivered = new ArrayList<>();
        InProcessEventPublisher publisher = new InProcessEventPublisher(txManager, namedJdbcTemplate);
        publisher.subscribe(EventTopics.ORDER_EVENTS_V1, event -> delivered.add(event.eventId()));

        OutboxRelay relay = new OutboxRelay(
                namedJdbcTemplate, txManager, publisher, clock, meterRegistry, properties
        );

        // Layer 2: OutboxRelayScheduler must NOT poll before ApplicationReadyEvent fires
        OutboxRelayScheduler scheduler = new OutboxRelayScheduler(relay);
        scheduler.poll();
        assertThat(delivered).isEmpty();
        assertThat(loadEvent(subscribedEvent.eventId()).status()).isEqualTo(OutboxStatus.PENDING);
        assertThat(loadEvent(unsubscribedEvent.eventId()).status()).isEqualTo(OutboxStatus.PENDING);
        assertThat(loadEvent(unsubscribedEvent.eventId()).retryCount()).isZero();

        // Once ApplicationReadyEvent fires, scheduler polls:
        // - unsubscribedEvent fails with NoEventSubscribersException (NOT silently PUBLISHED!)
        // - subscribedEvent is delivered cleanly
        scheduler.onApplicationReady();
        scheduler.poll();
        assertThat(delivered).containsExactly(subscribedEvent.eventId());
        assertThat(loadEvent(subscribedEvent.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
        assertThat(loadEvent(unsubscribedEvent.eventId()).status()).isEqualTo(OutboxStatus.PENDING);
        assertThat(loadEvent(unsubscribedEvent.eventId()).retryCount()).isEqualTo(1);
        assertThat(loadEvent(unsubscribedEvent.eventId()).lastError()).contains("NoEventSubscribersException");

        // Remaining 5 retries exhaust -> FAILED + mercato_outbox_failed_total alert
        for (int attempt = 2; attempt <= 6; attempt++) {
            clock.set(loadEvent(unsubscribedEvent.eventId()).nextRetryAt());
            assertThat(relay.pollOnce()).isEqualTo(1);
        }
        assertThat(loadEvent(unsubscribedEvent.eventId()).status()).isEqualTo(OutboxStatus.FAILED);
        assertThat(failedCount()).isEqualTo(1.0);
    }

    @Test
    void consumerSwallowingSqlErrorTriggersAbortedTxProbeAndRollsBack() {
        OutboxEvent stored = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_swallow", "chk_swallow", 1L, "mercato.order.created")
        );

        InProcessEventPublisher publisher = new InProcessEventPublisher(txManager, namedJdbcTemplate);
        publisher.subscribe(EventTopics.ORDER_EVENTS_V1, event ->
                inboxGuard.executeOnce("swallow-consumer", event, () -> {
                    jdbcTemplate.update(
                            "INSERT INTO mercato_outbox.test_business_records (id, note) VALUES (?, ?)",
                            "ord_swallow", "should-rollback-on-aborted-tx"
                    );
                    try {
                        // Triggers PostgreSQL division-by-zero error, moving tx into 25P02 aborted state
                        jdbcTemplate.queryForObject("SELECT 1 / 0", Integer.class);
                    } catch (RuntimeException swallowed) {
                        // Intentionally swallow SQL error and return normally!
                    }
                })
        );

        OutboxRelay relay = new OutboxRelay(
                namedJdbcTemplate, txManager, publisher, clock, meterRegistry, properties
        );

        // SELECT 1 probe catches 25P02 aborted tx -> rolls back consumer tx and schedules retry (NOT PUBLISHED!)
        assertThat(relay.pollOnce()).isEqualTo(1);

        OutboxEvent row = loadEvent(stored.eventId());
        assertThat(row.status()).isEqualTo(OutboxStatus.PENDING);
        assertThat(row.retryCount()).isEqualTo(1);
        assertThat(row.lastError()).contains("25P02");
        assertThat(countBusinessRecords("ord_swallow")).isZero();
        assertThat(countProcessedEvents("swallow-consumer", stored.eventId())).isZero();
    }

    @Test
    void nonRetryableExceptionFailsFastOnFirstAttemptRollsBackIsolatesTopicsAndAllowsReplay() {
        OutboxEvent firstOrderEvent = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_nr_1", "chk_nr", 1L, "mercato.order.created")
        );
        OutboxEvent secondOrderEvent = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_nr_1", "chk_nr", 2L, "mercato.order.paid")
        );
        OutboxEvent otherTopicSamePartitionEvent = writeInTx(
                EventTopics.PAYMENT_EVENTS_V1,
                sampleEnvelope("payment", "pay_nr_1", "chk_nr", 1L, "mercato.payment.confirmed")
        );

        Logger relayLogger = (Logger) LoggerFactory.getLogger(OutboxRelay.class);
        ListAppender<ILoggingEvent> logAppender = new ListAppender<>();
        logAppender.start();
        relayLogger.addAppender(logAppender);

        try {
            AtomicBoolean shouldFailFirst = new AtomicBoolean(true);
            AtomicInteger firstOrderInvocations = new AtomicInteger(0);
            List<UUID> deliveredOrder = new ArrayList<>();

            TransactionTemplate requiredTx = new TransactionTemplate(txManager);
            requiredTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);

            InProcessEventPublisher publisher = new InProcessEventPublisher(txManager, namedJdbcTemplate);
            publisher.subscribe(EventTopics.ORDER_EVENTS_V1, event -> requiredTx.executeWithoutResult(status ->
                    inboxGuard.executeOnce("non-retryable-order-consumer", event, () -> {
                        if (event.eventId().equals(firstOrderEvent.eventId())) {
                            firstOrderInvocations.incrementAndGet();
                            jdbcTemplate.update(
                                    "INSERT INTO mercato_outbox.test_business_records (id, note) VALUES (?, ?)",
                                    "ord_nr_1", "applied-by-consumer"
                            );
                            if (shouldFailFirst.get()) {
                                throw new NonRetryableEventException("Invalid\u0000payload\u0000rejected");
                            }
                        }
                        deliveredOrder.add(event.eventId());
                        recordConsumerEffect(event.eventId(), "non-retryable-order-consumer");
                    })
            ));
            publisher.subscribe(EventTopics.PAYMENT_EVENTS_V1, event -> requiredTx.executeWithoutResult(status ->
                    inboxGuard.executeOnce("non-retryable-payment-consumer", event, () -> {
                        deliveredOrder.add(event.eventId());
                        recordConsumerEffect(event.eventId(), "non-retryable-payment-consumer");
                    })
            ));

            OutboxRelay relay = new OutboxRelay(
                    namedJdbcTemplate, txManager, publisher, clock, meterRegistry, properties
            );

            // Single pollOnce():
            // - firstOrderEvent transitions straight to FAILED on attempt 1 (does NOT burn 5 retries)
            // - secondOrderEvent on the SAME (topic, partition_key) stays blocked (PENDING)
            // - otherTopicSamePartitionEvent on a DIFFERENT topic with same partition_key publishes freely
            int processed = relay.pollOnce();
            assertThat(processed).isEqualTo(2);
            assertThat(firstOrderInvocations.get()).isEqualTo(1);
            assertThat(deliveredOrder).containsExactly(otherTopicSamePartitionEvent.eventId());

            // 1. Consumer business row and processed_events marker BOTH rolled back
            assertThat(countBusinessRecords("ord_nr_1")).isZero();
            assertThat(countProcessedEvents("non-retryable-order-consumer", firstOrderEvent.eventId())).isZero();
            assertThat(countConsumerEffects(firstOrderEvent.eventId(), "non-retryable-order-consumer")).isZero();

            // 2. Event is immediately FAILED with retry_count = 0, sanitized last_error, metric +1, ERROR log
            OutboxEvent failedRow = loadEvent(firstOrderEvent.eventId());
            assertThat(failedRow.status()).isEqualTo(OutboxStatus.FAILED);
            assertThat(failedRow.retryCount()).isZero();
            assertThat(failedRow.lastError())
                    .isEqualTo("NonRetryableEventException: Invalidpayloadrejected")
                    .doesNotContain("\u0000");
            assertThat(failedCount()).isEqualTo(1.0);

            assertThat(logAppender.list)
                    .anySatisfy(logEvent -> {
                        assertThat(logEvent.getLevel()).isEqualTo(Level.ERROR);
                        assertThat(logEvent.getFormattedMessage())
                                .contains("event_id=" + firstOrderEvent.eventId())
                                .contains("partition_key=chk_nr")
                                .contains("aggregate_id=ord_nr_1")
                                .contains("non_retryable=true")
                                .contains("Invalidpayloadrejected");
                    });

            // 3. Same (topic, partition_key) stays blocked; different topic already published
            assertThat(loadEvent(secondOrderEvent.eventId()).status()).isEqualTo(OutboxStatus.PENDING);
            assertThat(loadEvent(otherTopicSamePartitionEvent.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
            assertThat(relay.pollOnce()).isZero();

            // 4. Replay resets to PENDING (retry_count = 0) and delivers both order events in order once fixed
            shouldFailFirst.set(false);
            clock.advance(Duration.ofMinutes(1));
            OutboxEvent replayed = replayService.replay(firstOrderEvent.eventId(), "ops-hank", "payload fixed");
            assertThat(replayed.status()).isEqualTo(OutboxStatus.PENDING);
            assertThat(replayed.retryCount()).isZero();
            assertThat(replayed.lastError()).isNull();

            assertThat(relay.pollOnce()).isEqualTo(2);
            assertThat(deliveredOrder).containsExactly(
                    otherTopicSamePartitionEvent.eventId(),
                    firstOrderEvent.eventId(),
                    secondOrderEvent.eventId()
            );
            assertThat(loadEvent(firstOrderEvent.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
            assertThat(loadEvent(secondOrderEvent.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
            assertThat(countBusinessRecords("ord_nr_1")).isEqualTo(1);
            assertThat(countProcessedEvents("non-retryable-order-consumer", firstOrderEvent.eventId())).isEqualTo(1);
            assertThat(countProcessedEvents("non-retryable-order-consumer", secondOrderEvent.eventId())).isEqualTo(1);
            assertThat(countPendingOrFailedRows()).isZero();
        } finally {
            relayLogger.detachAppender(logAppender);
        }
    }

    @Test
    void wrappedNonRetryableExceptionInCauseChainFailsFastOnFirstAttempt() {
        OutboxEvent stored = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_nr_wrap", "chk_nr_wrap", 1L, "mercato.order.created")
        );

        AtomicInteger consumerInvocations = new AtomicInteger(0);
        TransactionTemplate requiredTx = new TransactionTemplate(txManager);
        requiredTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);

        InProcessEventPublisher publisher = new InProcessEventPublisher(txManager, namedJdbcTemplate);
        publisher.subscribe(EventTopics.ORDER_EVENTS_V1, event -> requiredTx.executeWithoutResult(status ->
                inboxGuard.executeOnce("wrapped-nr-consumer", event, () -> {
                    consumerInvocations.incrementAndGet();
                    jdbcTemplate.update(
                            "INSERT INTO mercato_outbox.test_business_records (id, note) VALUES (?, ?)",
                            "ord_nr_wrap", "should-rollback"
                    );
                    throw new RuntimeException("wrapped", new NonRetryableEventException("REJECTED"));
                })
        ));

        OutboxRelay relay = new OutboxRelay(
                namedJdbcTemplate, txManager, publisher, clock, meterRegistry, properties
        );

        // Single pollOnce() detects NonRetryableEventException in cause chain -> immediate FAILED
        assertThat(relay.pollOnce()).isEqualTo(1);
        assertThat(consumerInvocations.get()).isEqualTo(1);
        assertThat(countBusinessRecords("ord_nr_wrap")).isZero();
        assertThat(countProcessedEvents("wrapped-nr-consumer", stored.eventId())).isZero();

        OutboxEvent failedRow = loadEvent(stored.eventId());
        assertThat(failedRow.status()).isEqualTo(OutboxStatus.FAILED);
        assertThat(failedRow.retryCount()).isZero();
        assertThat(failedRow.lastError()).isEqualTo("NonRetryableEventException: REJECTED");
        assertThat(failedCount()).isEqualTo(1.0);

        // No further retries occur
        assertThat(relay.pollOnce()).isZero();
        assertThat(consumerInvocations.get()).isEqualTo(1);
    }

    @Test
    void nonRetryableExceptionWrappingOutOfMemoryErrorRetriesSixAttemptsBeforeFailed() {
        OutboxEvent stored = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_nr_oom", "chk_nr_oom", 1L, "mercato.order.created")
        );

        AtomicInteger consumerInvocations = new AtomicInteger(0);
        TransactionTemplate requiredTx = new TransactionTemplate(txManager);
        requiredTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);

        InProcessEventPublisher publisher = new InProcessEventPublisher(txManager, namedJdbcTemplate);
        publisher.subscribe(EventTopics.ORDER_EVENTS_V1, event -> requiredTx.executeWithoutResult(status ->
                inboxGuard.executeOnce("nr-oom-consumer", event, () -> {
                    consumerInvocations.incrementAndGet();
                    throw new NonRetryableEventException("x", new OutOfMemoryError("transient"));
                })
        ));

        OutboxRelay relay = new OutboxRelay(
                namedJdbcTemplate, txManager, publisher, clock, meterRegistry, properties
        );

        // Must NOT fast-fail on attempt 1: retries through 1 initial + 5 auto-retries = 6 attempts,
        // committing retry/FAILED state and rethrowing the cause-chain OutOfMemoryError post-commit on each attempt
        for (int attempt = 1; attempt <= 6; attempt++) {
            assertThatThrownBy(relay::pollOnce)
                    .isInstanceOf(OutOfMemoryError.class)
                    .hasMessageContaining("transient");
            OutboxEvent row = loadEvent(stored.eventId());
            if (attempt < 6) {
                assertThat(row.status()).isEqualTo(OutboxStatus.PENDING);
                assertThat(row.retryCount()).isEqualTo(attempt);
                assertThat(row.lastError()).contains("transient");
                assertThat(failedCount()).isZero();
                clock.set(row.nextRetryAt());
            } else {
                assertThat(row.status()).isEqualTo(OutboxStatus.FAILED);
                assertThat(row.retryCount()).isEqualTo(5);
                assertThat(row.lastError()).contains("transient");
            }
        }

        assertThat(consumerInvocations.get()).isEqualTo(6);
        assertThat(failedCount()).isEqualTo(1.0);
        assertThat(relay.pollOnce()).isZero();
    }

    @Test
    void sameKeyConsumerReentrantWriteCompletesWithoutDeadlock() {
        OutboxEvent initial = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_reentrant", "chk_reentrant", 1L, "mercato.order.created")
        );

        AtomicReference<OutboxEvent> followUpRef = new AtomicReference<>();
        List<UUID> delivered = new ArrayList<>();

        InProcessEventPublisher publisher = new InProcessEventPublisher(txManager, namedJdbcTemplate);
        publisher.subscribe(EventTopics.ORDER_EVENTS_V1, event ->
                inboxGuard.executeOnce("reentrant-consumer", event, () -> {
                    delivered.add(event.eventId());
                    if (event.eventId().equals(initial.eventId())) {
                        // Consumer runs in InProcessEventPublisher's REQUIRES_NEW tx and writes a follow-up
                        // event to the EXACT same (topic, partition_key) with zero deadlock!
                        OutboxEvent followUp = outboxWriter.write(
                                EventTopics.ORDER_EVENTS_V1,
                                sampleEnvelope("order", "ord_reentrant", "chk_reentrant", 2L, "mercato.order.follow_up")
                        );
                        followUpRef.set(followUp);
                    }
                })
        );

        OutboxRelay relay = new OutboxRelay(
                namedJdbcTemplate, txManager, publisher, clock, meterRegistry, properties
        );

        // Single poll processes initial event; Tx1b sees follow-up and advances partition (not IDLE)
        assertThat(relay.pollSingle()).isTrue();
        OutboxEvent followUp = followUpRef.get();
        assertThat(followUp).isNotNull();
        assertThat(loadEvent(initial.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
        assertThat(loadEvent(followUp.eventId()).status()).isEqualTo(OutboxStatus.PENDING);

        Map<String, Object> partitionAfterFirst = loadPartition(EventTopics.ORDER_EVENTS_V1, "chk_reentrant");
        assertThat(partitionAfterFirst.get("status")).isEqualTo("ACTIVE");
        assertThat(((Number) partitionAfterFirst.get("head_sequence_id")).longValue())
                .isEqualTo(followUp.sequenceId());

        // Next poll picks up and publishes the follow-up event cleanly, then transitions to IDLE
        assertThat(relay.pollOnce()).isEqualTo(1);
        assertThat(delivered).containsExactly(initial.eventId(), followUp.eventId());
        assertThat(loadEvent(followUp.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
        assertThat(loadPartition(EventTopics.ORDER_EVENTS_V1, "chk_reentrant").get("status")).isEqualTo("IDLE");
    }

    @Test
    void slowConsumerDoesNotBlockConcurrentBusinessWriterOnSameKey() throws Exception {
        OutboxEvent firstEvent = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_slow_1", "chk_slow", 1L, "mercato.order.created")
        );

        CountDownLatch consumerPaused = new CountDownLatch(1);
        CountDownLatch releaseConsumer = new CountDownLatch(1);
        List<UUID> delivered = new CopyOnWriteArrayList<>();

        InProcessEventPublisher publisher = new InProcessEventPublisher(txManager, namedJdbcTemplate);
        publisher.subscribe(EventTopics.ORDER_EVENTS_V1, event -> {
            if (event.eventId().equals(firstEvent.eventId())) {
                consumerPaused.countDown();
                awaitLatch(releaseConsumer);
            }
            delivered.add(event.eventId());
        });

        OutboxRelay relay = new OutboxRelay(
                namedJdbcTemplate, txManager, publisher, clock, meterRegistry, properties
        );

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Boolean> relayFuture = pool.submit(relay::pollSingle);
            assertThat(consumerPaused.await(5, TimeUnit.SECONDS)).isTrue();

            // While consumer is paused inside Tx2, a concurrent business writer inserts on the
            // EXACT same (topic, partition_key) and must commit immediately (well under 2s)!
            Future<OutboxEvent> writerFuture = pool.submit(() -> writeInTx(
                    EventTopics.ORDER_EVENTS_V1,
                    sampleEnvelope("order", "ord_slow_1", "chk_slow", 2L, "mercato.order.paid")
            ));
            OutboxEvent secondEvent = writerFuture.get(2, TimeUnit.SECONDS);
            assertThat(secondEvent.sequenceId()).isGreaterThan(firstEvent.sequenceId());

            // Release consumer -> first event commits PUBLISHED and partition advances to secondEvent (NOT IDLE!)
            releaseConsumer.countDown();
            assertThat(relayFuture.get(5, TimeUnit.SECONDS)).isTrue();

            assertThat(loadEvent(firstEvent.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
            assertThat(loadEvent(secondEvent.eventId()).status()).isEqualTo(OutboxStatus.PENDING);

            Map<String, Object> partitionAfterFirst = loadPartition(EventTopics.ORDER_EVENTS_V1, "chk_slow");
            assertThat(partitionAfterFirst.get("status")).isEqualTo("ACTIVE");
            assertThat(((Number) partitionAfterFirst.get("head_sequence_id")).longValue())
                    .isEqualTo(secondEvent.sequenceId());

            // Next poll publishes secondEvent and transitions partition to IDLE
            assertThat(relay.pollOnce()).isEqualTo(1);
            assertThat(delivered).containsExactly(firstEvent.eventId(), secondEvent.eventId());
            assertThat(loadEvent(secondEvent.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
            assertThat(loadPartition(EventTopics.ORDER_EVENTS_V1, "chk_slow").get("status")).isEqualTo("IDLE");
        }
    }

    @Test
    void leaseExpiryTakeoverRejectsStaleWorkerFencingToken() throws Exception {
        OutboxEvent event = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_lease", "chk_lease", 1L, "mercato.order.created")
        );

        CountDownLatch workerAInTx2 = new CountDownLatch(1);
        CountDownLatch releaseWorkerA = new CountDownLatch(1);
        AtomicReference<String> workerAOwner = new AtomicReference<>();
        AtomicReference<String> workerBOwner = new AtomicReference<>();

        EventPublisher publisherA = e -> {
            workerAOwner.set((String) loadPartition(EventTopics.ORDER_EVENTS_V1, "chk_lease").get("lease_owner"));
            workerAInTx2.countDown();
            awaitLatch(releaseWorkerA);
        };
        EventPublisher publisherB = e -> {
            workerBOwner.set((String) loadPartition(EventTopics.ORDER_EVENTS_V1, "chk_lease").get("lease_owner"));
            requiresNewTx.executeWithoutResult(status ->
                    inboxGuard.executeOnce("lease-consumer", e, () ->
                            recordConsumerEffect(e.eventId(), "lease-consumer")
                    )
            );
        };

        OutboxRelay workerA = new OutboxRelay(namedJdbcTemplate, txManager, publisherA, clock, meterRegistry, properties);
        OutboxRelay workerB = new OutboxRelay(namedJdbcTemplate, txManager, publisherB, clock, meterRegistry, properties);

        Logger relayLogger = (Logger) LoggerFactory.getLogger(OutboxRelay.class);
        ListAppender<ILoggingEvent> logAppender = new ListAppender<>();
        logAppender.start();
        relayLogger.addAppender(logAppender);

        try (ExecutorService pool = Executors.newFixedThreadPool(1)) {
            Future<Boolean> futureA = pool.submit(workerA::pollSingle);
            assertThat(workerAInTx2.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(workerAOwner.get()).isNotBlank();

            // Advance MutableClock past leaseDuration (30s -> +31s)
            clock.advance(Duration.ofSeconds(31));

            // Worker B takes over expired lease, publishes, and commits Tx1b (PUBLISHED -> IDLE)
            assertThat(workerB.pollOnce()).isEqualTo(1);
            assertThat(workerBOwner.get()).isNotBlank().isNotEqualTo(workerAOwner.get());
            assertThat(loadEvent(event.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
            assertThat(loadPartition(EventTopics.ORDER_EVENTS_V1, "chk_lease").get("status")).isEqualTo("IDLE");

            // Release Worker A -> stale Tx1b fencing check rejects overwrite cleanly
            releaseWorkerA.countDown();
            assertThat(futureA.get(5, TimeUnit.SECONDS)).isFalse();

            // Zero corruption: event stays PUBLISHED, partition stays IDLE, WARN logged
            assertThat(loadEvent(event.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
            Map<String, Object> partitionAfter = loadPartition(EventTopics.ORDER_EVENTS_V1, "chk_lease");
            assertThat(partitionAfter.get("status")).isEqualTo("IDLE");
            assertThat(partitionAfter.get("head_sequence_id")).isNull();
            assertThat(partitionAfter.get("lease_owner")).isNull();
            assertThat(countConsumerEffects(event.eventId(), "lease-consumer")).isEqualTo(1);
            assertThat(logAppender.list)
                    .anySatisfy(logEvent -> {
                        assertThat(logEvent.getLevel()).isEqualTo(Level.WARN);
                        assertThat(logEvent.getFormattedMessage()).contains("fencing rejected");
                    });
        } finally {
            relayLogger.detachAppender(logAppender);
        }
    }

    @Test
    void concurrentWriterAndRelayIdleTransitionNeverLosesWakeup() throws Exception {
        OutboxEvent firstEvent = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_idle_race", "chk_idle_race", 1L, "mercato.order.created")
        );

        CountDownLatch relayBeforeTx1b = new CountDownLatch(1);
        CountDownLatch releaseRelayToTx1b = new CountDownLatch(1);
        CountDownLatch writerInsertedUncommitted = new CountDownLatch(1);
        CountDownLatch allowWriterCommit = new CountDownLatch(1);

        List<UUID> delivered = new CopyOnWriteArrayList<>();
        OutboxRelay relay = new OutboxRelay(
                namedJdbcTemplate, txManager, event -> delivered.add(event.eventId()), clock, meterRegistry, properties
        ) {
            @Override
            protected void beforeMarkPublished(OutboxEvent event) {
                if (event.eventId().equals(firstEvent.eventId())) {
                    relayBeforeTx1b.countDown();
                    awaitLatch(releaseRelayToTx1b);
                }
            }
        };

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Boolean> relayFuture = pool.submit(relay::pollSingle);
            assertThat(relayBeforeTx1b.await(5, TimeUnit.SECONDS)).isTrue();

            // Writer starts tx, inserts E2 (sees ACTIVE in outbox_partitions), holds tx open
            Future<OutboxEvent> writerFuture = pool.submit(() -> txTemplate.execute(status -> {
                OutboxEvent second = outboxWriter.write(
                        EventTopics.ORDER_EVENTS_V1,
                        sampleEnvelope("order", "ord_idle_race", "chk_idle_race", 2L, "mercato.order.paid")
                );
                writerInsertedUncommitted.countDown();
                awaitLatch(allowWriterCommit);
                return second;
            }));
            assertThat(writerInsertedUncommitted.await(5, TimeUnit.SECONDS)).isTrue();

            // Release relay into Tx1b while writer's E2 is STILL uncommitted;
            // Tx1b uses non-blocking pg_try_advisory_xact_lock -> returns false immediately (ZERO blocking!),
            // marks E1 PUBLISHED, keeps partition ACTIVE at E1 with next_retry_at = now + idleRecheckDelay (200ms).
            releaseRelayToTx1b.countDown();
            assertThat(relayFuture.get(2, TimeUnit.SECONDS)).isTrue();

            assertThat(loadEvent(firstEvent.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
            Map<String, Object> deferredPartition = loadPartition(EventTopics.ORDER_EVENTS_V1, "chk_idle_race");
            assertThat(deferredPartition.get("status")).isEqualTo("ACTIVE");
            assertThat(((Number) deferredPartition.get("head_sequence_id")).longValue())
                    .isEqualTo(firstEvent.sequenceId());
            assertThat(deferredPartition.get("lease_owner")).isNull();
            assertThat(deferredPartition.get("lease_until")).isNull();

            // While Thread 1 STILL holds the advisory lock on chk_idle_race, relay immediately
            // claims and publishes an unrelated partition keyB with zero stalling!
            OutboxEvent unrelatedEvent = writeInTx(
                    EventTopics.ORDER_EVENTS_V1,
                    sampleEnvelope("order", "ord_unrelated_d3", "chk_unrelated_d3", 1L, "mercato.order.created")
            );
            assertThat(relay.pollOnce()).isEqualTo(1);
            assertThat(loadEvent(unrelatedEvent.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
            assertThat(delivered).containsExactly(firstEvent.eventId(), unrelatedEvent.eventId());

            // Now Thread 1 commits E2; advance clock by idleRecheckDelay (200ms) ->
            // next pollOnce() advances chk_idle_race from PUBLISHED E1 to PENDING E2 and publishes E2 cleanly!
            allowWriterCommit.countDown();
            OutboxEvent secondEvent = writerFuture.get(5, TimeUnit.SECONDS);

            clock.advance(properties.getIdleRecheckDelay());
            assertThat(relay.pollOnce()).isEqualTo(1);
            assertThat(delivered).containsExactly(firstEvent.eventId(), unrelatedEvent.eventId(), secondEvent.eventId());
            assertThat(loadEvent(secondEvent.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
            assertThat(loadEvent(secondEvent.eventId()).retryCount()).isZero();
            assertThat(loadPartition(EventTopics.ORDER_EVENTS_V1, "chk_idle_race").get("status")).isEqualTo("IDLE");
        }
    }

    @Test
    void reconcileMissingPartitionsHealsMissingAndIdlePartitionsWithoutTouchingActive() {
        OffsetDateTime t0 = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);

        // Simulate an old rolling-upgrade pod inserting directly into outbox_events without outbox_partitions
        long pendingSeq = insertRawV1Event(
                jdbcTemplate, EventTopics.ORDER_EVENTS_V1, "chk_missing_pending", "PENDING", t0, t0
        );
        long failedSeq = insertRawV1Event(
                jdbcTemplate, EventTopics.ORDER_EVENTS_V1, "chk_missing_failed", "FAILED", t0, t0
        );

        List<UUID> delivered = new ArrayList<>();
        OutboxRelay relay = new OutboxRelay(
                namedJdbcTemplate, txManager, event -> delivered.add(event.eventId()), clock, meterRegistry, properties
        );

        // Hot Tx1a claim path does not see missing partitions
        assertThat(relay.pollOnce()).isZero();
        assertThat(delivered).isEmpty();

        // Reconciler inserts missing ACTIVE and BLOCKED partitions
        assertThat(relay.reconcileMissingPartitions()).isEqualTo(2);

        Map<String, Object> pendingPart = loadPartition(EventTopics.ORDER_EVENTS_V1, "chk_missing_pending");
        assertThat(pendingPart.get("status")).isEqualTo("ACTIVE");
        assertThat(((Number) pendingPart.get("head_sequence_id")).longValue()).isEqualTo(pendingSeq);

        Map<String, Object> failedPart = loadPartition(EventTopics.ORDER_EVENTS_V1, "chk_missing_failed");
        assertThat(failedPart.get("status")).isEqualTo("BLOCKED");
        assertThat(((Number) failedPart.get("head_sequence_id")).longValue()).isEqualTo(failedSeq);
        assertThat(failedPart.get("next_retry_at")).isNull();

        // Next poll publishes the reconciled PENDING event and transitions its partition to IDLE
        assertThat(relay.pollOnce()).isEqualTo(1);
        assertThat(delivered).hasSize(1);
        assertThat(loadPartition(EventTopics.ORDER_EVENTS_V1, "chk_missing_pending").get("status")).isEqualTo("IDLE");
        assertThat(loadPartition(EventTopics.ORDER_EVENTS_V1, "chk_missing_failed").get("status")).isEqualTo("BLOCKED");

        // Reconciler also wakes an IDLE partition when a missed PENDING event exists in outbox_events
        long missedOnIdleSeq = insertRawV1Event(
                jdbcTemplate, EventTopics.ORDER_EVENTS_V1, "chk_missing_pending", "PENDING", t0, t0
        );
        assertThat(relay.pollOnce()).isZero();
        assertThat(relay.reconcileMissingPartitions()).isEqualTo(1);

        Map<String, Object> wokenPart = loadPartition(EventTopics.ORDER_EVENTS_V1, "chk_missing_pending");
        assertThat(wokenPart.get("status")).isEqualTo("ACTIVE");
        assertThat(((Number) wokenPart.get("head_sequence_id")).longValue()).isEqualTo(missedOnIdleSeq);

        assertThat(relay.pollOnce()).isEqualTo(1);
        assertThat(delivered).hasSize(2);
        assertThat(loadPartition(EventTopics.ORDER_EVENTS_V1, "chk_missing_pending").get("status")).isEqualTo("IDLE");

        // Idempotent when nothing is missing
        assertThat(relay.reconcileMissingPartitions()).isZero();
    }

    @Test
    void expiredLeaseTakeoversAreCountedAndFailFastAfterMaxAttemptsWithoutDispatchingAgain() throws Exception {
        properties.setLeaseDuration(Duration.ofMillis(200));
        properties.setMaxAutoRetries(5);

        OutboxEvent event = writeInTx(
                EventTopics.ORDER_EVENTS_V1,
                sampleEnvelope("order", "ord_lease_cap", "chk_lease_cap", 1L, "mercato.order.created")
        );

        AtomicInteger consumerDispatches = new AtomicInteger(0);
        CountDownLatch releaseStaleWorkers = new CountDownLatch(1);
        List<CountDownLatch> enteredLatches = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            enteredLatches.add(new CountDownLatch(1));
        }

        Logger relayLogger = (Logger) LoggerFactory.getLogger(OutboxRelay.class);
        ListAppender<ILoggingEvent> logAppender = new ListAppender<>();
        logAppender.start();
        relayLogger.addAppender(logAppender);

        try (ExecutorService pool = Executors.newFixedThreadPool(6)) {
            List<Future<Boolean>> staleFutures = new ArrayList<>();

            // 1 initial attempt + 5 expired-lease takeovers = 6 total consumer dispatches
            for (int attempt = 0; attempt < 6; attempt++) {
                final int idx = attempt;
                EventPublisher slowPublisher = e -> {
                    consumerDispatches.incrementAndGet();
                    enteredLatches.get(idx).countDown();
                    awaitLatch(releaseStaleWorkers);
                    throw new RuntimeException("Slow worker #" + idx + " failed after lease expiry");
                };
                OutboxRelay worker = new OutboxRelay(
                        namedJdbcTemplate, txManager, slowPublisher, clock, meterRegistry, properties
                );
                staleFutures.add(pool.submit(worker::pollSingle));
                assertThat(enteredLatches.get(idx).await(5, TimeUnit.SECONDS)).isTrue();

                OutboxEvent snapshot = loadEvent(event.eventId());
                assertThat(snapshot.status()).isEqualTo(OutboxStatus.PENDING);
                assertThat(snapshot.retryCount()).isEqualTo(idx);

                // Advance MutableClock past 200ms leaseDuration so next worker takes over
                clock.advance(Duration.ofMillis(201));
            }

            assertThat(consumerDispatches.get()).isEqualTo(6);
            assertThat(failedCount()).isZero();

            // 7th claim after attempt 6 lease expires: Tx1a MUST NOT dispatch consumer again;
            // transitions event straight to FAILED, partition to BLOCKED, increments metric post-commit!
            OutboxRelay finalRelay = new OutboxRelay(
                    namedJdbcTemplate,
                    txManager,
                    e -> {
                        consumerDispatches.incrementAndGet();
                        throw new AssertionError("Consumer must NOT be dispatched after max lease takeovers");
                    },
                    clock,
                    meterRegistry,
                    properties
            );
            assertThat(finalRelay.pollOnce()).isEqualTo(1);
            assertThat(consumerDispatches.get()).isEqualTo(6);

            OutboxEvent failedRow = loadEvent(event.eventId());
            assertThat(failedRow.status()).isEqualTo(OutboxStatus.FAILED);
            assertThat(failedRow.retryCount()).isEqualTo(5);
            assertThat(failedRow.lastError()).contains("Lease expired after max delivery attempts");
            assertThat(failedCount()).isEqualTo(1.0);

            Map<String, Object> blockedPart = loadPartition(EventTopics.ORDER_EVENTS_V1, "chk_lease_cap");
            assertThat(blockedPart.get("status")).isEqualTo("BLOCKED");
            assertThat(blockedPart.get("next_retry_at")).isNull();
            assertThat(blockedPart.get("lease_owner")).isNull();

            assertThat(logAppender.list)
                    .anySatisfy(logEvent -> {
                        assertThat(logEvent.getLevel()).isEqualTo(Level.ERROR);
                        assertThat(logEvent.getFormattedMessage())
                                .contains("event_id=" + event.eventId())
                                .contains("Lease expired after max delivery attempts");
                    });

            // Release all 6 stale workers: fencing rejects every stale Tx1b with zero corruption
            releaseStaleWorkers.countDown();
            for (Future<Boolean> future : staleFutures) {
                assertThat(future.get(5, TimeUnit.SECONDS)).isFalse();
            }

            assertThat(loadEvent(event.eventId()).status()).isEqualTo(OutboxStatus.FAILED);
            assertThat(loadPartition(EventTopics.ORDER_EVENTS_V1, "chk_lease_cap").get("status")).isEqualTo("BLOCKED");
            assertThat(failedCount()).isEqualTo(1.0);
        } finally {
            relayLogger.detachAppender(logAppender);
        }
    }

    @Test
    void v2MigrationBackfillsActiveAndBlockedPartitionsAccurately() {
        String dbName = "outbox_v2_backfill_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        jdbcTemplate.execute("CREATE DATABASE " + dbName);
        try {
            PGSimpleDataSource isolatedDs = newDatabaseDataSource(dbName);
            // Migrate V1 ONLY
            Flyway.configure()
                    .dataSource(isolatedDs)
                    .schemas("mercato_outbox")
                    .defaultSchema("mercato_outbox")
                    .createSchemas(true)
                    .locations("classpath:db/migration/outbox")
                    .target("1")
                    .validateMigrationNaming(true)
                    .load()
                    .migrate();

            JdbcTemplate isolatedJdbc = new JdbcTemplate(isolatedDs);
            OffsetDateTime t0 = OffsetDateTime.ofInstant(Instant.parse("2026-12-27T10:00:00Z"), ZoneOffset.UTC);

            // Partition A: 1 PUBLISHED + 2 PENDING -> should backfill ACTIVE at first PENDING
            insertRawV1Event(isolatedJdbc, EventTopics.ORDER_EVENTS_V1, "chk_part_a", "PUBLISHED", t0, t0);
            long partAHeadSeq = insertRawV1Event(
                    isolatedJdbc, EventTopics.ORDER_EVENTS_V1, "chk_part_a", "PENDING", t0.plusSeconds(10), t0
            );
            insertRawV1Event(isolatedJdbc, EventTopics.ORDER_EVENTS_V1, "chk_part_a", "PENDING", t0.plusSeconds(20), t0);

            // Partition B: 1 FAILED + 2 PENDING -> should backfill BLOCKED at FAILED
            long partBHeadSeq = insertRawV1Event(
                    isolatedJdbc, EventTopics.ORDER_EVENTS_V1, "chk_part_b", "FAILED", t0.plusSeconds(5), t0
            );
            insertRawV1Event(isolatedJdbc, EventTopics.ORDER_EVENTS_V1, "chk_part_b", "PENDING", t0.plusSeconds(15), t0);

            // Partition C: PUBLISHED only -> should NOT appear in outbox_partitions
            insertRawV1Event(isolatedJdbc, EventTopics.ORDER_EVENTS_V1, "chk_part_c", "PUBLISHED", t0, t0);

            // Now apply V2 migration
            Flyway.configure()
                    .dataSource(isolatedDs)
                    .schemas("mercato_outbox")
                    .defaultSchema("mercato_outbox")
                    .locations("classpath:db/migration/outbox")
                    .validateMigrationNaming(true)
                    .load()
                    .migrate();

            List<Map<String, Object>> rows = isolatedJdbc.queryForList(
                    "SELECT topic, partition_key, head_sequence_id, status, next_retry_at, lease_until, lease_owner, updated_at "
                            + "FROM mercato_outbox.outbox_partitions ORDER BY partition_key"
            );
            assertThat(rows).hasSize(2);

            Map<String, Object> partA = rows.get(0);
            assertThat(partA.get("partition_key")).isEqualTo("chk_part_a");
            assertThat(partA.get("status")).isEqualTo("ACTIVE");
            assertThat(((Number) partA.get("head_sequence_id")).longValue()).isEqualTo(partAHeadSeq);
            assertThat(partA.get("next_retry_at")).isNotNull();
            assertThat(partA.get("lease_until")).isNull();
            assertThat(partA.get("lease_owner")).isNull();
            assertThat(partA.get("updated_at")).isNotNull();

            Map<String, Object> partB = rows.get(1);
            assertThat(partB.get("partition_key")).isEqualTo("chk_part_b");
            assertThat(partB.get("status")).isEqualTo("BLOCKED");
            assertThat(((Number) partB.get("head_sequence_id")).longValue()).isEqualTo(partBHeadSeq);
            assertThat(partB.get("next_retry_at")).isNull();
            assertThat(partB.get("lease_until")).isNull();
            assertThat(partB.get("lease_owner")).isNull();
            assertThat(partB.get("updated_at")).isNotNull();
        } finally {
            jdbcTemplate.execute("DROP DATABASE IF EXISTS " + dbName + " WITH (FORCE)");
        }
    }

    @Test
    void blockedPartitionWithFiveThousandEventsUnanalyzedUsesActiveHeadIndexWithoutStall() {
        String dbName = "outbox_b1_5k_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        jdbcTemplate.execute("CREATE DATABASE " + dbName);
        try {
            PGSimpleDataSource benchDs = newDatabaseDataSource(dbName);
            Flyway.configure()
                    .dataSource(benchDs)
                    .schemas("mercato_outbox")
                    .defaultSchema("mercato_outbox")
                    .createSchemas(true)
                    .locations("classpath:db/migration/outbox")
                    .validateMigrationNaming(true)
                    .load()
                    .migrate();

            JdbcTemplate benchJdbc = new JdbcTemplate(benchDs);
            NamedParameterJdbcTemplate benchNamedJdbc = new NamedParameterJdbcTemplate(benchDs);
            PlatformTransactionManager benchTxManager = new DataSourceTransactionManager(benchDs);
            TransactionTemplate benchTx = new TransactionTemplate(benchTxManager);

            // Seed WITHOUT running ANALYZE:
            // 1 FAILED event + 5,000 PENDING events behind it on one blocked partition
            OffsetDateTime baseTime = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
            long failedHeadSeq = insertRawV1Event(
                    benchJdbc, EventTopics.ORDER_EVENTS_V1, "chk_blocked_5k", "FAILED", baseTime, baseTime
            );
            benchJdbc.update(
                    """
                    INSERT INTO mercato_outbox.outbox_partitions (
                        topic, partition_key, head_sequence_id, status, next_retry_at, lease_until, lease_owner, updated_at
                    ) VALUES (?, ?, ?, 'BLOCKED', NULL, NULL, NULL, ?)
                    """,
                    EventTopics.ORDER_EVENTS_V1, "chk_blocked_5k", failedHeadSeq, baseTime
            );

            // Bulk-insert 5,000 PENDING events behind the FAILED event on the blocked partition (zero ANALYZE!)
            benchJdbc.update(
                    """
                    INSERT INTO mercato_outbox.outbox_events (
                        event_id, aggregate_type, aggregate_id, partition_key, aggregate_version,
                        event_type, schema_version, topic, idempotency_key, correlation_id,
                        payload, status, retry_count, next_retry_at, occurred_at, created_at
                    )
                    SELECT
                        gen_random_uuid(),
                        'order',
                        'ord_blk_' || g,
                        'chk_blocked_5k',
                        g + 1,
                        'mercato.order.step',
                        1,
                        ?,
                        'ord_blk_' || g || ':v' || (g + 1),
                        'req_blk_' || g,
                        '{"step":"blocked"}'::jsonb,
                        'PENDING',
                        0,
                        ?,
                        ?,
                        ?
                    FROM generate_series(1, 5000) AS g
                    """,
                    EventTopics.ORDER_EVENTS_V1, baseTime, baseTime, baseTime
            );

            // Insert 1 healthy PENDING event on another partition (ACTIVE)
            OutboxWriter benchWriter = new OutboxWriter(benchNamedJdbc, objectMapper, clock, properties);
            OutboxEvent healthyEvent = benchTx.execute(status -> benchWriter.write(
                    EventTopics.ORDER_EVENTS_V1,
                    sampleEnvelope("order", "ord_healthy_1", "chk_healthy_1", 1L, "mercato.order.created")
            ));

            // Capture real EXPLAIN (ANALYZE, BUFFERS) of the exact Tx1a claim query WITHOUT running ANALYZE
            List<String> planLines = benchNamedJdbc.queryForList(
                    """
                    EXPLAIN (ANALYZE, BUFFERS)
                    SELECT topic, partition_key, head_sequence_id
                    FROM mercato_outbox.outbox_partitions
                    WHERE status = 'ACTIVE'
                      AND next_retry_at <= :now
                      AND (lease_until IS NULL OR lease_until <= :now)
                    ORDER BY head_sequence_id ASC
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                    """,
                    new MapSqlParameterSource("now", baseTime),
                    String.class
            );
            String explainOutput = String.join("\n", planLines);
            System.out.println("=== B1 5,000-ROW UNANALYZED EXPLAIN (ANALYZE, BUFFERS) ===\n" + explainOutput);

            assertThat(explainOutput).contains("Index Scan using idx_outbox_partitions_active_head");

            // Measure wall-clock timing of OutboxRelay.pollOnce()
            List<UUID> delivered = new ArrayList<>();
            OutboxRelay benchRelay = new OutboxRelay(
                    benchNamedJdbc, benchTxManager, event -> delivered.add(event.eventId()),
                    clock, new SimpleMeterRegistry(), properties
            );

            long startNanos = System.nanoTime();
            int processed = benchRelay.pollOnce();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            System.out.println("=== B1 5,000-ROW UNANALYZED pollOnce() WALL-CLOCK: " + elapsedMs + " ms ===");

            assertThat(processed).isEqualTo(1);
            assertThat(delivered).containsExactly(healthyEvent.eventId());
            assertThat(elapsedMs).isLessThan(1000L);

            Integer stillPendingOnBlocked = benchJdbc.queryForObject(
                    "SELECT COUNT(*) FROM mercato_outbox.outbox_events WHERE partition_key = 'chk_blocked_5k' AND status = 'PENDING'",
                    Integer.class
            );
            assertThat(stillPendingOnBlocked).isEqualTo(5000);
        } finally {
            jdbcTemplate.execute("DROP DATABASE IF EXISTS " + dbName + " WITH (FORCE)");
        }
    }

    private Map<String, Object> loadPartition(String topic, String partitionKey) {
        return jdbcTemplate.queryForMap(
                """
                SELECT topic, partition_key, head_sequence_id, status, next_retry_at, lease_until, lease_owner, updated_at
                FROM mercato_outbox.outbox_partitions
                WHERE topic = ? AND partition_key = ?
                """,
                topic,
                partitionKey
        );
    }

    private static PGSimpleDataSource newDatabaseDataSource(String dbName) {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setServerNames(new String[]{POSTGRES.getHost()});
        ds.setPortNumbers(new int[]{POSTGRES.getFirstMappedPort()});
        ds.setDatabaseName(dbName);
        ds.setUser(POSTGRES.getUsername());
        ds.setPassword(POSTGRES.getPassword());
        return ds;
    }

    private static long insertRawV1Event(
            JdbcTemplate targetJdbc,
            String topic,
            String partitionKey,
            String status,
            OffsetDateTime nextRetryAt,
            OffsetDateTime occurredAt
    ) {
        UUID eventId = UUID.randomUUID();
        Long seq = targetJdbc.queryForObject(
                """
                INSERT INTO mercato_outbox.outbox_events (
                    event_id, aggregate_type, aggregate_id, partition_key, aggregate_version,
                    event_type, schema_version, topic, idempotency_key, correlation_id,
                    payload, status, retry_count, next_retry_at, occurred_at, created_at
                ) VALUES (
                    ?, 'order', 'ord_' || ?, ?, 1,
                    'mercato.order.created', 1, ?, 'idem_' || ?, 'corr_' || ?,
                    '{"ok":true}'::jsonb, ?, 0, ?, ?, ?
                )
                RETURNING sequence_id
                """,
                Long.class,
                eventId, eventId.toString().substring(0, 8), partitionKey,
                topic, eventId.toString(), eventId.toString().substring(0, 8),
                status, nextRetryAt, occurredAt, occurredAt
        );
        return Objects.requireNonNull(seq);
    }

    @Test
    void relayRestoresThePollerBetweenFailureUntracedDeliveryAndRetry() {
        OutboxEvent first = writeInTrace(TraceFlags.getSampled(), untracedEnvelope());
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        Map<String, String> previous = MDC.getCopyOfContextMap();
        try (OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(SdkTracerProvider.builder()
                        .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build())
                .build()) {
            var beans = new StaticListableBeanFactory(Map.of("telemetry", sdk));
            InProcessEventPublisher publisher = new OutboxAutoConfiguration().inProcessEventPublisher(
                    txManager, namedJdbcTemplate, beans.getBeanProvider(OpenTelemetry.class));
            List<SpanContext> calls = new ArrayList<>();
            publisher.subscribe(EventTopics.ORDER_EVENTS_V1, event -> {
                calls.add(Span.current().getSpanContext());
                MDC.put("consumer", "topic");
                if (calls.size() == 1) {
                    throw new IllegalStateException("first attempt");
                }
            });
            publisher.subscribeAll(event -> {
                assertThat(MDC.get("consumer")).isNull();
                calls.add(Span.current().getSpanContext());
            });
            OutboxRelay relay = new OutboxRelay(namedJdbcTemplate, txManager, publisher, clock, meterRegistry, properties);
            Span poller = sdk.getTracer("test").spanBuilder("poll").startSpan();
            Map<String, String> outer = Map.of("correlation_id", "scheduler");
            MDC.setContextMap(outer);
            try (Scope ignored = poller.makeCurrent()) {
                Context before = Context.current();
                relay.pollOnce();
                assertThat(loadEvent(first.eventId()).retryCount()).isOne();
                assertThat(Context.current()).isSameAs(before);
                assertThat(MDC.getCopyOfContextMap()).isEqualTo(outer);
                OutboxEvent second;
                try (Scope root = Context.root().makeCurrent()) {
                    second = writeInTx(EventTopics.ORDER_EVENTS_V1, untracedEnvelope());
                }
                relay.pollOnce();
                assertThat(loadEvent(second.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
                clock.advance(Duration.ofSeconds(11));
                relay.pollOnce();
                assertThat(loadEvent(first.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
                assertThat(Context.current()).isSameAs(before);
                assertThat(MDC.getCopyOfContextMap()).isEqualTo(outer);

                var spans = exporter.getFinishedSpanItems();
                assertThat(spans).hasSize(5);
                assertThat(spans).extracting(span -> span.getSpanContext()).containsExactlyElementsOf(calls);
                assertThat(calls).extracting(SpanContext::getSpanId).doesNotHaveDuplicates();
                for (int i : List.of(0, 3, 4)) {
                    assertThat(spans.get(i).getTraceId()).isEqualTo(TRACE_ID);
                    assertThat(spans.get(i).getParentSpanId()).isEqualTo(SPAN_ID);
                    assertThat(spans.get(i).getParentSpanContext().isRemote()).isTrue();
                }
                assertThat(spans.subList(1, 3)).allSatisfy(span -> {
                    assertThat(span.getParentSpanContext().isValid()).isFalse();
                    assertThat(span.getTraceId()).isNotIn(TRACE_ID, poller.getSpanContext().getTraceId());
                });
            } finally {
                poller.end();
            }
        } finally {
            MDC.setContextMap(previous);
        }
    }

    @Test
    void anEnvelopeWithoutTraceparentTakesTheCurrentTraceSampledOrNot() {
        for (TraceFlags flags : List.of(TraceFlags.getSampled(), TraceFlags.getDefault())) {
            OutboxEvent written = writeInTrace(flags, untracedEnvelope());

            String expected = "00-" + TRACE_ID + "-" + SPAN_ID + "-" + flags.asHex();
            assertThat(written.traceparent()).isEqualTo(expected);
            OutboxEvent stored = loadEvent(written.eventId());
            assertThat(stored.traceparent()).isEqualTo(expected);
            assertThat(objectMapper.readTree(stored.payload()).get("traceparent").asString()).isEqualTo(expected);
        }
    }

    @Test
    void anEnvelopeWithoutTraceparentStaysSoWithoutATrace() {
        OutboxEvent written = writeInTx(EventTopics.ORDER_EVENTS_V1, untracedEnvelope());

        OutboxEvent stored = loadEvent(written.eventId());
        assertThat(stored.traceparent()).isNull();
        assertThat(objectMapper.readTree(stored.payload()).get("traceparent").isNull()).isTrue();
    }

    @Test
    void theCallersTraceparentIsKept() {
        EventEnvelope<Map<String, String>> envelope = sampleEnvelope("order", "ord_kept", "ord_kept", 1, "created");

        OutboxEvent written = writeInTrace(TraceFlags.getSampled(), envelope);

        OutboxEvent stored = loadEvent(written.eventId());
        assertThat(stored.traceparent()).isEqualTo(envelope.traceparent());
        assertThat(objectMapper.readTree(stored.payload()).get("traceparent").asString())
                .isEqualTo(envelope.traceparent());
    }

    @Test
    void retryAndFailureLogsNameTheTraceAndReplayKeepsIt() {
        properties.setMaxAutoRetries(1);
        OutboxEvent written = writeInTrace(TraceFlags.getSampled(), untracedEnvelope());
        OutboxRelay relay = new OutboxRelay(namedJdbcTemplate, txManager, event -> {
            throw new IllegalStateException("broker down");
        }, clock, meterRegistry, properties);
        ListAppender<ILoggingEvent> logAppender = new ListAppender<>();
        Logger relayLogger = (Logger) LoggerFactory.getLogger(OutboxRelay.class);
        logAppender.start();
        relayLogger.addAppender(logAppender);
        try {
            relay.pollOnce();
            clock.advance(Duration.ofMinutes(10));
            relay.pollOnce();
        } finally {
            relayLogger.detachAppender(logAppender);
        }

        assertThat(logAppender.list).extracting(ILoggingEvent::getFormattedMessage)
                .filteredOn(message -> message.contains("event_id=" + written.eventId()))
                .hasSize(2)
                .allSatisfy(message -> assertThat(message).contains(
                        "correlation_id=" + written.correlationId(), "traceparent=" + written.traceparent()));
        assertThat(loadEvent(written.eventId()).status()).isEqualTo(OutboxStatus.FAILED);

        assertThat(replayService.replay(written.eventId()).traceparent()).isEqualTo(written.traceparent());
        assertThat(loadEvent(written.eventId()).traceparent()).isEqualTo(written.traceparent());
    }

    private OutboxEvent writeInTrace(TraceFlags flags, EventEnvelope<Map<String, String>> envelope) {
        SpanContext context = SpanContext.createFromRemoteParent(TRACE_ID, SPAN_ID, flags, TraceState.getDefault());
        try (Scope scope = Span.wrap(context).makeCurrent()) {
            return writeInTx(EventTopics.ORDER_EVENTS_V1, envelope);
        }
    }

    private EventEnvelope<Map<String, String>> untracedEnvelope() {
        String id = "ord_" + uuidGenerator.generate();
        return sampleEnvelope("order", id, id, 1, "created").withTraceparent(null);
    }

    private OutboxEvent writeInTx(String topic, EventEnvelope<Map<String, String>> envelope) {
        return txTemplate.execute(status -> outboxWriter.write(topic, envelope));
    }

    private EventEnvelope<Map<String, String>> sampleEnvelope(
            String aggregateType,
            String aggregateId,
            String partitionKey,
            long aggregateVersion,
            String eventType
    ) {
        UUID eventId = uuidGenerator.generate();
        return EventEnvelope.<Map<String, String>>builder()
                .eventId(eventId)
                .eventType(eventType)
                .schemaVersion(1)
                .source("mercato/" + aggregateType)
                .occurredAt(clock.instant())
                .aggregateType(aggregateType)
                .aggregateId(aggregateId)
                .aggregateVersion(aggregateVersion)
                .partitionKey(partitionKey)
                .checkoutId(partitionKey)
                .sellerId("sel_self_operated")
                .idempotencyKey(aggregateId + ":v" + aggregateVersion + ":" + eventType)
                .correlationId("req_" + aggregateId)
                .traceparent("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
                .data(Map.of("aggregateId", aggregateId, "partitionKey", partitionKey))
                .build();
    }

    private OutboxEvent loadEvent(UUID eventId) {
        return jdbcTemplate.queryForObject(
                """
                SELECT
                    sequence_id, event_id, aggregate_type, aggregate_id, partition_key,
                    aggregate_version, event_type, schema_version, topic, idempotency_key,
                    correlation_id, causation_id, traceparent, payload::text AS payload,
                    status, retry_count, next_retry_at, last_error, occurred_at, published_at, created_at
                FROM mercato_outbox.outbox_events
                WHERE event_id = ?
                """,
                OutboxEventRowMapper.INSTANCE,
                eventId
        );
    }

    private void recordConsumerEffect(UUID eventId, String consumerGroup) {
        jdbcTemplate.update(
                "INSERT INTO mercato_outbox.test_consumer_effects (event_id, consumer_group) VALUES (?, ?)",
                eventId,
                consumerGroup
        );
    }

    private int countConsumerEffects(UUID eventId, String consumerGroup) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mercato_outbox.test_consumer_effects WHERE event_id = ? AND consumer_group = ?",
                Integer.class,
                eventId,
                consumerGroup
        );
        return count != null ? count : 0;
    }

    private int countProcessedEvents(String consumerGroup, UUID eventId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mercato_outbox.processed_events WHERE consumer_group = ? AND event_id = ?",
                Integer.class,
                consumerGroup,
                eventId
        );
        return count != null ? count : 0;
    }

    private int countBusinessRecords(String id) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mercato_outbox.test_business_records WHERE id = ?",
                Integer.class,
                id
        );
        return count != null ? count : 0;
    }

    private int countOutboxRows() {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mercato_outbox.outbox_events",
                Integer.class
        );
        return count != null ? count : 0;
    }

    private int countPendingOrFailedRows() {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mercato_outbox.outbox_events WHERE status IN ('PENDING', 'FAILED')",
                Integer.class
        );
        return count != null ? count : 0;
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for race barrier");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(ex);
        }
    }

    /** Over all topics. */
    private double failedCount() {
        return meterRegistry.get(OutboxRelay.FAILED_METRIC_NAME).counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count)
                .sum();
    }
}
