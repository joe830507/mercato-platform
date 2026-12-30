package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.stream.Collectors;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * A real Keycloak with this repository's realms. They are imported unchanged except for a client that may use
 * password grants, because the real clients forbid them, and known secrets for the service accounts. Password grants
 * skip TOTP and the login pages; {@link TestBrowser} goes through those.
 */
final class TestKeycloak extends GenericContainer<TestKeycloak> {

    static final String SYNC_SECRET = "test-only-sync-secret";
    static final String AUDIT_SECRET = "test-only-audit-secret";

    private static final String MASTER_ADMIN = "test-only-admin";

    private static final Path REALMS = Path.of("../../mercato-infra/local/keycloak");
    private static final String TEST_CLIENT = "mercato-test";
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    TestKeycloak() {
        super(DockerImageName.parse("quay.io/keycloak/keycloak:26.8.4"));
        withCommand("start-dev", "--import-realm");
        withEnv("KC_HEALTH_ENABLED", "true");
        withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", MASTER_ADMIN);
        withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", MASTER_ADMIN);
        withCopyToContainer(realm("mercato-buyer"), "/opt/keycloak/data/import/mercato-buyer-realm.json");
        withCopyToContainer(realm("mercato-staff"), "/opt/keycloak/data/import/mercato-staff-realm.json");
        withExposedPorts(8080, 9000);
        waitingFor(Wait.forHttp("/health/ready").forPort(9000).withStartupTimeout(Duration.ofMinutes(4)));
    }

    String issuer(String realm) {
        return "http://" + getHost() + ":" + getMappedPort(8080) + "/realms/" + realm;
    }

    String accessToken(String realm, String username, String password) throws Exception {
        HttpResponse<String> response = login(realm, username, password, "openid");
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body()).get("access_token").asString();
    }

    HttpResponse<String> login(String realm, String username, String password, String scope) throws Exception {
        return token(realm, Map.of(
                "grant_type", "password", "client_id", TEST_CLIENT, "scope", scope,
                "username", username, "password", password));
    }

    HttpResponse<String> refresh(String realm, String refreshToken) throws Exception {
        return token(realm, Map.of(
                "grant_type", "refresh_token", "client_id", TEST_CLIENT, "refresh_token", refreshToken));
    }

    /** Signs out of the session the refresh token belongs to. */
    int logout(String realm, String refreshToken) throws Exception {
        return post(realm, "logout", Map.of("client_id", TEST_CLIENT, "refresh_token", refreshToken)).statusCode();
    }

    /** Calls the Admin API as {@code mercato-iam-sync}; {@code path} starts after the realm. */
    HttpResponse<String> admin(String realm, String method, String path, String body) throws Exception {
        return admin(token(realm, Map.of("grant_type", "client_credentials",
                "client_id", "mercato-iam-sync", "client_secret", SYNC_SECRET)), realm, method, path, body);
    }

    /** Calls the Admin API as the administrator of the master realm, who may do anything. */
    HttpResponse<String> masterAdmin(String realm, String method, String path, String body) throws Exception {
        return admin(token("master", Map.of("grant_type", "password", "client_id", "admin-cli",
                "username", MASTER_ADMIN, "password", MASTER_ADMIN)), realm, method, path, body);
    }

    private HttpResponse<String> admin(HttpResponse<String> login, String realm, String method, String path,
                                       String body) throws Exception {
        String token = JSON.readTree(login.body()).get("access_token").asString();
        return HTTP.send(HttpRequest.newBuilder(URI.create(issuer(realm).replace("/realms/", "/admin/realms/") + path))
                        .header("Authorization", "Bearer " + token)
                        .header("Content-Type", "application/json")
                        .method(method, body == null
                                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /**
     * @param credentials comma-separated JSON objects, or empty
     * @return the new user's id
     */
    String createUser(String realm, String email, boolean enabled, String credentials) throws Exception {
        HttpResponse<String> response = admin(realm, "POST", "/users", """
                {"username": "%s", "email": "%s", "firstName": "Test", "lastName": "User", "emailVerified": true,
                 "enabled": %s, "credentials": [%s]}
                """.formatted(email, email, enabled, credentials));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        String location = response.headers().firstValue("Location").orElseThrow();
        return location.substring(location.lastIndexOf('/') + 1);
    }

    static JsonNode claims(String token) {
        return JSON.readTree(Base64.getUrlDecoder().decode(token.split("\\.")[1]));
    }

    private HttpResponse<String> token(String realm, Map<String, String> fields) throws Exception {
        return post(realm, "token", fields);
    }

    private HttpResponse<String> post(String realm, String endpoint, Map<String, String> fields) throws Exception {
        String form = fields.entrySet().stream()
                .map(field -> field.getKey() + "=" + URLEncoder.encode(field.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        return HTTP.send(
                HttpRequest.newBuilder(URI.create(issuer(realm) + "/protocol/openid-connect/" + endpoint))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(form))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static Transferable realm(String name) {
        try {
            ObjectNode realm = (ObjectNode) JSON.readTree(Files.readString(REALMS.resolve(name + "-realm.json")));
            ObjectNode testClient = null;
            for (JsonNode client : realm.withArray("clients")) {
                if (client.get("publicClient").asBoolean() && testClient == null) {
                    testClient = ((ObjectNode) client).deepCopy();
                }
                if ("mercato-iam-sync".equals(client.get("clientId").asString())) {
                    ((ObjectNode) client).put("secret", SYNC_SECRET);
                }
                if ("mercato-audit-reader".equals(client.get("clientId").asString())) {
                    ((ObjectNode) client).put("secret", AUDIT_SECRET);
                }
            }
            testClient.put("clientId", TEST_CLIENT).put("directAccessGrantsEnabled", true);
            realm.withArray("clients").add(testClient);
            return Transferable.of(JSON.writeValueAsString(realm));
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
