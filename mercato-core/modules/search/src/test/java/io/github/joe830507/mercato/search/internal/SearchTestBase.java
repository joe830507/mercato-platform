package io.github.joe830507.mercato.search.internal;

import com.zaxxer.hikari.HikariDataSource;
import io.github.joe830507.mercato.catalog.api.CatalogEvents;
import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuSnapshot;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import io.github.joe830507.mercato.libs.outbox.InProcessEventPublisher;
import io.github.joe830507.mercato.libs.outbox.InboxGuard;
import io.github.joe830507.mercato.libs.outbox.OutboxEvent;
import io.github.joe830507.mercato.libs.outbox.OutboxProperties;
import io.github.joe830507.mercato.libs.outbox.OutboxStatus;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.github.joe830507.mercato.search.api.ProductHit;
import io.github.joe830507.mercato.search.api.ProductPage;
import io.github.joe830507.mercato.search.api.ProductQuery;
import io.github.joe830507.mercato.search.api.ProductSort;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentSkipListMap;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

/**
 * Runs the module against real PostgreSQL. The {@code mercato_catalog} schema does not exist here, so
 * any query that touched it would fail.
 */
abstract class SearchTestBase {

    static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    private static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();
    static final HikariDataSource DATA_SOURCE = new HikariDataSource();

    static {
        POSTGRES.start();
        DATA_SOURCE.setJdbcUrl(POSTGRES.getJdbcUrl() + "&reWriteBatchedInserts=true");
        DATA_SOURCE.setUsername(POSTGRES.getUsername());
        DATA_SOURCE.setPassword(POSTGRES.getPassword());
        for (String module : List.of("outbox", "search")) {
            Flyway.configure().dataSource(DATA_SOURCE).schemas("mercato_" + module)
                    .locations("classpath:db/migration/" + module).load().migrate();
        }
    }

    static final JdbcTransactionManager TRANSACTIONS = new JdbcTransactionManager(DATA_SOURCE);
    static final JdbcClient JDBC = JdbcClient.create(DATA_SOURCE);
    static final ObjectMapper JSON = new ObjectMapper();

    /** What the catalog module would return. */
    final Map<String, ProductSnapshot> catalogProducts = new ConcurrentSkipListMap<>();
    final ProductIndexRepository repository = new ProductIndexRepository(JDBC);
    final InProcessEventPublisher publisher = new InProcessEventPublisher(TRANSACTIONS, new JdbcTemplate(DATA_SOURCE));
    final ProductIndexer indexer = new ProductIndexer(
            repository,
            new InboxGuard(new NamedParameterJdbcTemplate(DATA_SOURCE),
                    Clock.fixed(T0, ZoneOffset.UTC), new OutboxProperties()),
            JSON,
            publisher);
    final SearchService search = new SearchService(repository, catalog(), TRANSACTIONS, 3);

    @BeforeEach
    void emptyIndex() {
        JDBC.sql("TRUNCATE mercato_search.product_index").update();
    }

    private CatalogModuleApi catalog() {
        return (CatalogModuleApi) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {CatalogModuleApi.class}, (proxy, method, args) ->
                        switch (method.getName()) {
                            case "listProductIds" -> catalogProducts.keySet().stream()
                                    .filter(id -> id.compareTo((String) args[0]) > 0)
                                    .limit((int) args[1])
                                    .toList();
                            case "findProducts" -> ((Collection<?>) args[0]).stream()
                                    .map(catalogProducts::get)
                                    .filter(product -> product != null)
                                    .toList();
                            default -> throw new UnsupportedOperationException(method.getName());
                        });
    }

    static SkuSnapshot sku(String specName, long price) {
        return sku(specName, price, SkuStatus.ACTIVE);
    }

    static SkuSnapshot sku(String specName, long price, SkuStatus status) {
        return new SkuSnapshot(
                "sku_" + UUID.randomUUID(), "sel_self_operated", specName, status, price, "TWD", 1, null, null, null);
    }

    static ProductSnapshot product(String id, String title, SkuSnapshot... skus) {
        return product(id, 1, ProductStatus.ACTIVE, title, List.of("cat"), T0, skus);
    }

    static ProductSnapshot product(
            String id, long version, ProductStatus status, String title, List<String> path, Instant listedAt,
            SkuSnapshot... skus) {
        return new ProductSnapshot(id, version, status, path.getLast(), path, title, "", listedAt, List.of(skus), null, null, null);
    }

    void index(ProductSnapshot... products) {
        List.of(products).forEach(repository::upsertIfNewer);
    }

    /** Delivers through the real publisher, which gives the consumer its own transaction. */
    void publish(OutboxEvent event) {
        publisher.publish(event);
    }

    static OutboxEvent event(ProductSnapshot product) {
        EventEnvelope<ProductSnapshot> envelope = envelope(product);
        return new OutboxEvent(1, envelope.eventId(), "product", product.productId(), product.productId(),
                product.version(), CatalogEvents.PRODUCT_CHANGED, 1, EventTopics.CATALOG_EVENTS_V1,
                envelope.idempotencyKey(), "correlation", null, null, JSON.writeValueAsString(envelope), OutboxStatus.PENDING, 0, T0, null, T0, null, T0);
    }

    static EventEnvelope<ProductSnapshot> envelope(ProductSnapshot product) {
        return EventEnvelope.<ProductSnapshot>builder()
                .eventId(UUID.randomUUID())
                .eventType(CatalogEvents.PRODUCT_CHANGED)
                .source("mercato/catalog")
                .occurredAt(T0)
                .aggregateType("product")
                .aggregateId(product.productId())
                .aggregateVersion(product.version())
                .idempotencyKey(product.productId() + ":v" + product.version())
                .correlationId("correlation")
                .data(product)
                .build();
    }

    static ProductQuery keyword(String keyword) {
        return new ProductQuery(keyword, null, null, null, null, 100, null);
    }

    List<String> find(String keyword) {
        return ids(search.search(keyword(keyword)));
    }

    static List<String> ids(ProductPage page) {
        return page.items().stream().map(ProductHit::productId).toList();
    }

    /** Follows the cursor to the end. */
    List<String> findAll(String keyword, String categoryId, Long min, Long max, ProductSort sort, int size) {
        List<String> found = new ArrayList<>();
        String cursor = null;
        do {
            ProductPage page = search.search(new ProductQuery(keyword, categoryId, min, max, sort, size, cursor));
            found.addAll(ids(page));
            cursor = page.nextCursor();
        } while (cursor != null);
        return found;
    }
}
