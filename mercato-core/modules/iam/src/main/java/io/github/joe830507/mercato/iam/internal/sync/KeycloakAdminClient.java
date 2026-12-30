package io.github.joe830507.mercato.iam.internal.sync;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import org.springframework.web.util.UriUtils;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Changes users of one realm through the Keycloak Admin API. Tokens and Admin calls must use the same host name as
 * the issuer, or Keycloak rejects the token's audience.
 */
class KeycloakAdminClient {

    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(5);
    private static final String REALMS_PATH = "/realms/";

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(CALL_TIMEOUT)
            .build();
    private final ObjectMapper json;
    private final URI tokenUri;
    private final String usersUri;
    private final String bruteForceUri;
    private final String tokenRequest;

    KeycloakAdminClient(ObjectMapper json, String issuerUri, String clientId, String clientSecret) {
        int realms = issuerUri.lastIndexOf(REALMS_PATH);
        if (realms < 0) {
            throw new IllegalStateException("The issuer URI must look like <host>/realms/<realm>");
        }
        this.json = json;
        this.tokenUri = URI.create(issuerUri + "/protocol/openid-connect/token");
        String adminUri = issuerUri.substring(0, realms) + "/admin" + issuerUri.substring(realms);
        this.usersUri = adminUri + "/users/";
        this.bruteForceUri = adminUri + "/attack-detection/brute-force/users/";
        this.tokenRequest = "grant_type=client_credentials&client_id=" + encode(clientId)
                + "&client_secret=" + encode(clientSecret);
    }

    /**
     * Gets a token for a few calls about one user.
     *
     * @param deadlineNanos {@link System#nanoTime()} after which every call fails
     */
    User open(String accountId, long deadlineNanos) {
        HttpRequest.Builder request = HttpRequest.newBuilder(tokenUri)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(BodyPublishers.ofString(tokenRequest));
        String token = read("token", send("token", request, deadlineNanos)).path("access_token").asString("");
        if (token.isEmpty()) {
            throw new KeycloakSyncException("INVALID_RESPONSE token", false);
        }
        return new User(UriUtils.encodePathSegment(accountId, StandardCharsets.UTF_8), token, deadlineNanos);
    }

    /** One Keycloak user. */
    final class User {

        private final String id;
        private final String token;
        private final long deadlineNanos;

        private User(String id, String token, long deadlineNanos) {
            this.id = id;
            this.token = token;
            this.deadlineNanos = deadlineNanos;
        }

        boolean isEnabled() {
            JsonNode enabled = read("read-user", call("read-user", request(usersUri + id).GET())).path("enabled");
            if (!enabled.isBoolean()) {
                throw new KeycloakSyncException("INVALID_RESPONSE read-user", false);
            }
            return enabled.asBoolean();
        }

        /** Keycloak leaves every property alone that the request does not mention. */
        void setEnabled(boolean enabled) {
            call(enabled ? "enable" : "disable",
                    request(usersUri + id).PUT(BodyPublishers.ofString("{\"enabled\":" + enabled + "}")));
        }

        /** Ends every session, which also invalidates its refresh tokens. */
        void logout() {
            call("logout", request(usersUri + id + "/logout").POST(BodyPublishers.noBody()));
        }

        /** Lifts a brute force lockout. */
        void unlock() {
            call("unlock", request(bruteForceUri + id).DELETE());
        }

        /** Types of the credentials the user has set up, such as {@code password} and {@code otp}. */
        Set<String> credentialTypes() {
            return read("read-credentials", call("read-credentials", request(usersUri + id + "/credentials").GET()))
                    .valueStream()
                    .map(credential -> credential.path("type").asString(""))
                    .collect(Collectors.toUnmodifiableSet());
        }

        /** Sends a link with which the user completes the given required actions. */
        void sendActionsEmail(List<String> actions) {
            call("setup-email", request(usersUri + id + "/execute-actions-email")
                    .PUT(BodyPublishers.ofString(json.writeValueAsString(actions))));
        }

        private HttpRequest.Builder request(String uri) {
            return HttpRequest.newBuilder(URI.create(uri))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json");
        }

        private String call(String step, HttpRequest.Builder request) {
            return send(step, request, deadlineNanos);
        }
    }

    /**
     * Limits the whole exchange including the body, unlike {@link HttpRequest.Builder#timeout}.
     */
    private String send(String step, HttpRequest.Builder request, long deadlineNanos) {
        long timeoutNanos = Math.min(CALL_TIMEOUT.toNanos(), deadlineNanos - System.nanoTime());
        if (timeoutNanos <= 0) {
            throw new KeycloakSyncException("DEADLINE " + step, false);
        }
        CompletableFuture<HttpResponse<String>> exchange =
                http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> response;
        try {
            response = exchange.get(timeoutNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException ex) {
            exchange.cancel(true);
            throw new KeycloakSyncException("TIMEOUT " + step, false);
        } catch (InterruptedException ex) {
            exchange.cancel(true);
            Thread.currentThread().interrupt();
            throw new KeycloakSyncException("INTERRUPTED " + step, false);
        } catch (ExecutionException ex) {
            throw new KeycloakSyncException(ex.getCause().getClass().getSimpleName() + " " + step, false);
        }
        int status = response.statusCode();
        if (status / 100 != 2) {
            boolean clientError = status / 100 == 4 && status != 408 && status != 429;
            throw new KeycloakSyncException("HTTP_" + status + " " + step, clientError);
        }
        return response.body();
    }

    private JsonNode read(String step, String body) {
        try {
            return json.readTree(body);
        } catch (JacksonException ex) {
            // The parser's message may quote the body.
            throw new KeycloakSyncException("INVALID_RESPONSE " + step, false);
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
