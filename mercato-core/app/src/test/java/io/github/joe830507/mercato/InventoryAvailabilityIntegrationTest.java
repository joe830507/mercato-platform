package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.inventory.api.InventoryModuleApi;
import io.github.joe830507.mercato.inventory.api.ReservationLine;
import io.github.joe830507.mercato.inventory.api.StockAdjustment;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.time.Instant;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** {@code GET /api/v1/inventory/availability} of docs/api/catalog-search-openapi.yaml, called anonymously. */
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "mercato.outbox.relay-scheduling-enabled=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.logging.export.otlp.enabled=false"
        }
)
class InventoryAvailabilityIntegrationTest {

    private static final String PATH = "/api/v1/inventory/availability";

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
    }

    private final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @Autowired
    private InventoryModuleApi inventory;

    @Autowired
    private ObjectMapper json;

    @Test
    void anonymousCallerLearnsOnlyWhetherEachSkuIsInStock() throws Exception {
        String inStock = newSku(7);
        String allReserved = newSku(3);
        inventory.reserve("chk_" + UUID.randomUUID(), Instant.now().plusSeconds(900), List.of(new ReservationLine(allReserved, 3)));
        String unknown = "sku_unknown";

        HttpResponse<String> response =
                get("?skuIds=" + String.join(",", unknown, inStock, allReserved, inStock, unknown));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control")).hasValueSatisfying(
                value -> assertThat(value).contains("no-store"));
        assertThat(response.headers().firstValue("X-Correlation-Id")).isPresent();
        // The whole body: no quantities or seller, merged duplicates, order of first appearance.
        assertThat(json.readTree(response.body())).isEqualTo(json.valueToTree(Map.of("items", List.of(
                Map.of("skuId", unknown, "inStock", false),
                Map.of("skuId", inStock, "inStock", true),
                Map.of("skuId", allReserved, "inStock", false)))));
    }

    @Test
    void limitsTheNumberOfDistinctSkus() throws Exception {
        String hundred = IntStream.range(0, 100).mapToObj(i -> "sku_" + i).collect(Collectors.joining(","));

        HttpResponse<String> accepted = get("?skuIds=" + hundred + ",sku_0,sku_1");
        assertThat(accepted.statusCode()).isEqualTo(200);
        assertThat(json.readTree(accepted.body()).get("items")).hasSize(100);

        assertInvalidRequest(get("?skuIds=" + hundred + ",sku_100"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "?skuIds=", "?skuIds=,", "?skuIds=a,,b", "?skuIds=a,", "?skuIds=,a", "?skuIds=a%20b", "?skuIds=a,%20b",
        "?skuIds=a.b", "?skuIds=%00", "?skuIds=%E9%8D%8B", "?skuIds=a%27%20OR%201=1",
        "?skuIds=a1234567890123456789012345678901234567890123456789012345678901234"
    })
    void invalidInputIsAClientError(String query) throws Exception {
        assertInvalidRequest(get(query));
    }

    @Test
    void acceptsAnIdOfTheMaximumLength() throws Exception {
        assertThat(get("?skuIds=" + "a".repeat(64)).statusCode()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"skuIds=%zz", "skuIds=%", "other=%zz"})
    void malformedPercentEncodingIsAClientError(String query) throws Exception {
        RawHttp.Response response = RawHttp.get(port, PATH + "?" + query, Map.of());

        assertThat(response.status()).as(response.body()).isEqualTo(400);
        assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo("INVALID_REQUEST");
    }

    @Test
    void aBadTokenIsStillRejected() throws Exception {
        RawHttp.Response response =
                RawHttp.get(port, PATH + "?skuIds=a", Map.of("Authorization", "Bearer not-a-token"));

        assertThat(response.status()).isEqualTo(401);
        assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo("UNAUTHENTICATED");
    }

    private void assertInvalidRequest(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                value -> assertThat(value).startsWith("application/problem+json"));
        JsonNode problem = json.readTree(response.body());
        assertThat(problem.get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(problem.get("correlationId").asString()).isNotBlank();
    }

    private HttpResponse<String> get(String query) throws IOException, InterruptedException {
        return http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + PATH + query)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private String newSku(int quantity) {
        String skuId = "sku_" + UUID.randomUUID();
        inventory.adjustStock(new StockAdjustment(
                "adj_" + UUID.randomUUID(), "sel_self_operated", skuId, quantity, "test stock", "acc_staff", "test"));
        return skuId;
    }
}
