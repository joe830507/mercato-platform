package io.github.joe830507.mercato.iam.internal.sync;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
 * Changes users and reads events of one realm through the Keycloak Admin API. Tokens and Admin calls must
 * use the same host name as the issuer, or Keycloak rejects the token's audience.
 */
class KeycloakAdminClient {

    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(5);
    private static final String REALMS_PATH = "/realms/";
    /** Short, because an unused link stays usable after the setup is done (section 5.4 of the IAM design). */
    private static final Duration SETUP_LINK_LIFESPAN = Duration.ofHours(1);

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(CALL_TIMEOUT)
            .build();
    private final ObjectMapper json;
    private final URI tokenUri;
    private final String usersUri;
    private final String userSearchUri;
    private final String bruteForceUri;
    private final String eventsUri;
    private final String adminEventsUri;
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
        this.userSearchUri = adminUri + "/users?briefRepresentation=true&exact=true&email=";
        this.bruteForceUri = adminUri + "/attack-detection/brute-force/users/";
        this.eventsUri = adminUri + "/events";
        this.adminEventsUri = adminUri + "/admin-events";
        this.tokenRequest = "grant_type=client_credentials&client_id=" + encode(clientId)
                + "&client_secret=" + encode(clientSecret);
    }

    /**
     * Gets a token for a few calls about one user.
     *
     * @param deadlineNanos {@link System#nanoTime()} after which every call fails
     */
    User open(String accountId, long deadlineNanos) {
        return new User(accountId, fetchToken(deadlineNanos), deadlineNanos);
    }

    /** Gets a token for a few calls about users whose id is not known yet. The deadline works as above. */
    Users openUsers(long deadlineNanos) {
        return new Users(fetchToken(deadlineNanos), deadlineNanos);
    }

    /** Gets a token for a few calls that read events. The deadline works as above. */
    Events openEvents(long deadlineNanos) {
        return new Events(fetchToken(deadlineNanos), deadlineNanos);
    }

    /** The user id under which Keycloak records what this client does. */
    String ownUserId(long deadlineNanos) {
        String[] token = fetchToken(deadlineNanos).split("\\.");
        try {
            String id = json.readTree(Base64.getUrlDecoder().decode(token[1])).path("sub").asString("");
            if (!id.isEmpty()) {
                return id;
            }
        } catch (JacksonException | IllegalArgumentException | ArrayIndexOutOfBoundsException ex) {
            // Falls through: the exception may quote the token.
        }
        throw new KeycloakSyncException("INVALID_RESPONSE token-subject", true);
    }

    private String fetchToken(long deadlineNanos) {
        HttpRequest.Builder request = HttpRequest.newBuilder(tokenUri)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(BodyPublishers.ofString(tokenRequest));
        String token = read("token", send("token", request, deadlineNanos)).path("access_token").asString("");
        if (token.isEmpty()) {
            throw new KeycloakSyncException("INVALID_RESPONSE token", false);
        }
        return token;
    }

    /** Finds and adds users. */
    final class Users {

        private final String token;
        private final long deadlineNanos;

        private Users(String token, long deadlineNanos) {
            this.token = token;
            this.deadlineNanos = deadlineNanos;
        }

        /**
         * Adds a user who cannot sign in until enabled.
         *
         * @return the new id, or empty if the email is taken
         * @throws InvalidEmailException if Keycloak does not accept the email
         */
        Optional<String> createDisabled(String email, List<String> requiredActions) {
            HttpResponse<String> response = exchange("create-user", adminRequest(userCollectionUri(), token)
                    .POST(BodyPublishers.ofString(json.writeValueAsString(Map.of(
                            "username", email,
                            "email", email,
                            "enabled", false,
                            "requiredActions", requiredActions)))), deadlineNanos);
            if (response.statusCode() == 409) {
                return Optional.empty();
            }
            if (response.statusCode() == 400) {
                // The email is the only value that did not come from this code.
                throw new InvalidEmailException();
            }
            String location = requireSuccess("create-user", response).headers().firstValue("Location").orElse("");
            String id = location.substring(location.lastIndexOf('/') + 1);
            if (id.isEmpty()) {
                throw new KeycloakSyncException("INVALID_RESPONSE create-user", false);
            }
            return Optional.of(id);
        }

        Optional<User> findByEmail(String email) {
            return read("find-user", send("find-user",
                    adminRequest(userSearchUri + encode(email), token).GET(), deadlineNanos))
                    .valueStream()
                    .filter(user -> email.equalsIgnoreCase(user.path("email").asString("")))
                    .findFirst()
                    .map(user -> new User(user.path("id").asString(""), token, deadlineNanos));
        }

        private String userCollectionUri() {
            return usersUri.substring(0, usersUri.length() - 1);
        }
    }

    /** Reads what Keycloak has recorded. */
    final class Events {

        private final String token;
        private final long deadlineNanos;

        private Events(String token, long deadlineNanos) {
            this.token = token;
            this.deadlineNanos = deadlineNanos;
        }

        JsonNode settings() {
            return read("read-event-settings",
                    send("read-event-settings", adminRequest(eventsUri + "/config", token).GET(), deadlineNanos));
        }

        /** Oldest first. Both times are included and count in milliseconds. */
        List<JsonNode> userEvents(Collection<String> types, Instant from, Instant to, int max) {
            return page("read-events", eventsUri + "?type=" + String.join("&type=", types) + "&", from, to, max);
        }

        /** Oldest first. Both times are included and count in milliseconds. */
        List<JsonNode> adminEvents(Instant from, Instant to, int max) {
            return page("read-admin-events", adminEventsUri + "?", from, to, max);
        }

        private List<JsonNode> page(String step, String uri, Instant from, Instant to, int max) {
            JsonNode events = read(step, send(step, adminRequest(uri + "direction=asc&dateFrom=" + from.toEpochMilli()
                    + "&dateTo=" + to.toEpochMilli() + "&max=" + max, token).GET(),
                    deadlineNanos));
            // Taking anything else for "no events" would move the cursor past events that were never read.
            if (!events.isArray() || events.valueStream().anyMatch(event -> !event.path("time").isIntegralNumber())) {
                throw new KeycloakSyncException("INVALID_RESPONSE " + step, false);
            }
            return events.valueStream().toList();
        }
    }

    /** One Keycloak user. */
    final class User {

        private final String accountId;
        /** Encoded for use in a path. */
        private final String id;
        private final String token;
        private final long deadlineNanos;

        private User(String accountId, String token, long deadlineNanos) {
            this.accountId = accountId;
            this.id = UriUtils.encodePathSegment(accountId, StandardCharsets.UTF_8);
            this.token = token;
            this.deadlineNanos = deadlineNanos;
        }

        String accountId() {
            return accountId;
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

        /**
         * Sends a link with which the user completes the given required actions. It lasts
         * {@link #SETUP_LINK_LIFESPAN}.
         *
         * @param redirectUri where the last page leads back to, registered for {@code clientId}; Keycloak shows no
         *                    link if it is blank
         */
        void sendActionsEmail(List<String> actions, String clientId, String redirectUri) {
            String query = "?lifespan=" + SETUP_LINK_LIFESPAN.toSeconds();
            if (redirectUri != null && !redirectUri.isBlank()) {
                query += "&client_id=" + encode(clientId) + "&redirect_uri=" + encode(redirectUri);
            }
            call("setup-email", request(usersUri + id + "/execute-actions-email" + query)
                    .PUT(BodyPublishers.ofString(json.writeValueAsString(actions))));
        }

        private HttpRequest.Builder request(String uri) {
            return adminRequest(uri, token);
        }

        private String call(String step, HttpRequest.Builder request) {
            return send(step, request, deadlineNanos);
        }
    }

    private static HttpRequest.Builder adminRequest(String uri, String token) {
        return HttpRequest.newBuilder(URI.create(uri))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json");
    }

    /** Returns the body of a successful response. */
    private String send(String step, HttpRequest.Builder request, long deadlineNanos) {
        return requireSuccess(step, exchange(step, request, deadlineNanos)).body();
    }

    /**
     * Returns a response of any status. Limits the whole exchange including the body, unlike
     * {@link HttpRequest.Builder#timeout}.
     */
    private HttpResponse<String> exchange(String step, HttpRequest.Builder request, long deadlineNanos) {
        long timeoutNanos = Math.min(CALL_TIMEOUT.toNanos(), deadlineNanos - System.nanoTime());
        if (timeoutNanos <= 0) {
            throw new KeycloakSyncException("DEADLINE " + step, false);
        }
        CompletableFuture<HttpResponse<String>> exchange =
                http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString());
        try {
            return exchange.get(timeoutNanos, TimeUnit.NANOSECONDS);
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
    }

    private static HttpResponse<String> requireSuccess(String step, HttpResponse<String> response) {
        int status = response.statusCode();
        if (status / 100 != 2) {
            boolean clientError = status / 100 == 4 && status != 408 && status != 429;
            throw new KeycloakSyncException("HTTP_" + status + " " + step, clientError);
        }
        return response;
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
