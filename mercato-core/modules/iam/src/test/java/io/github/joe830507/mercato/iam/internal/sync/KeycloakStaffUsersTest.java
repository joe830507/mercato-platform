package io.github.joe830507.mercato.iam.internal.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.sun.net.httpserver.HttpServer;
import io.github.joe830507.mercato.iam.internal.security.IamSecurityProperties;
import io.github.joe830507.mercato.iam.internal.security.IamSecurityProperties.RealmProperties;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakStaffUsers.StaffUser;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.json.JsonMapper;

/** Covers answers a healthy Keycloak does not give. {@code StaffOnboardingIntegrationTest} covers the real one. */
@ExtendWith(OutputCaptureExtension.class)
class KeycloakStaffUsersTest {

    private static final String EMAIL = "new+staff@example.com";
    private static final String TOKEN = "POST /realms/mercato-staff/protocol/openid-connect/token";
    private static final String CREATE = "POST /admin/realms/mercato-staff/users";
    private static final String FIND = "GET /admin/realms/mercato-staff/users"
            + "?briefRepresentation=true&exact=true&email=new%2Bstaff%40example.com";

    private record Answer(int status, String body) {
    }

    private final Map<String, Answer> answers = new ConcurrentHashMap<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            String request = exchange.getRequestMethod() + " " + exchange.getRequestURI();
            requests.add(request);
            exchange.getRequestBody().readAllBytes();
            Answer answer = answers.getOrDefault(request, new Answer(404, "{}"));
            if (request.equals(CREATE) && answer.status() == 201 && !answer.body().isEmpty()) {
                exchange.getResponseHeaders().add("Location", answer.body());
            }
            byte[] body = answer.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(answer.status(), body.length == 0 ? -1 : body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        answers.put(TOKEN, new Answer(200, "{\"access_token\": \"test-only-token\"}"));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void returnsTheIdOfTheNewUser() {
        answers.put(CREATE, new Answer(201, "http://localhost/admin/realms/mercato-staff/users/new-id"));

        assertThat(users("secret").findOrCreateDisabled(EMAIL)).isEqualTo(new StaffUser("new-id", true));
        assertThat(requests).containsExactly(TOKEN, CREATE);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            false | []                     | true
            false | [{"type": "password"}] | false
            false | [{"type": "otp"}]      | false
            true  | []                     | false
            """)
    void onlyADisabledUserWithoutCredentialsIsUnused(boolean enabled, String credentials, boolean unused) {
        answers.put(CREATE, new Answer(409, "{}"));
        answers.put(FIND, new Answer(200, "[{\"id\": \"old-id\", \"email\": \"NEW+staff@example.com\"}]"));
        answers.put("GET /admin/realms/mercato-staff/users/old-id", new Answer(200, "{\"enabled\": " + enabled + "}"));
        answers.put("GET /admin/realms/mercato-staff/users/old-id/credentials", new Answer(200, credentials));

        assertThat(users("secret").findOrCreateDisabled(EMAIL)).isEqualTo(new StaffUser("old-id", unused));
    }

    /** For example, the address is the user name of someone with another email. */
    @Test
    void takenEmailWithoutAMatchingUserIsNotUnused() {
        answers.put(CREATE, new Answer(409, "{}"));
        answers.put(FIND, new Answer(200, "[{\"id\": \"other\", \"email\": \"other@example.com\"}]"));

        assertThat(users("secret").findOrCreateDisabled(EMAIL)).isEqualTo(new StaffUser("", false));
    }

    @Test
    void emailKeycloakRefusesIsNotAnOutage() {
        answers.put(CREATE, new Answer(400, "{\"errorMessage\": \"error-invalid-email\"}"));

        assertThatExceptionOfType(InvalidEmailException.class)
                .isThrownBy(() -> users("secret").findOrCreateDisabled(EMAIL));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", textBlock = """
            POST /realms/mercato-staff/protocol/openid-connect/token | 401 | {}                 | ERROR | HTTP_401 token
            POST /realms/mercato-staff/protocol/openid-connect/token | 200 | {}                 | WARN  | INVALID_RESPONSE token
            POST /admin/realms/mercato-staff/users                   | 403 | {}                 | ERROR | HTTP_403 create-user
            POST /admin/realms/mercato-staff/users                   | 503 | new+staff@example.com | WARN | HTTP_503 create-user
            POST /admin/realms/mercato-staff/users                   | 201 | ''                 | WARN  | INVALID_RESPONSE create-user
            """)
    void failuresAreReportedWithoutPersonalData(
            String request, int status, String body, String level, String error, CapturedOutput output) {
        answers.put(CREATE, new Answer(201, "http://localhost/users/new-id"));
        answers.put(request, new Answer(status, body));

        assertThatExceptionOfType(KeycloakUnavailableException.class)
                .isThrownBy(() -> users("secret").findOrCreateDisabled(EMAIL)).withMessageContaining(error);
        assertThat(output).containsPattern(level + ".*error=" + error).doesNotContain(EMAIL);
    }

    @Test
    void missingSecretOnlyFailsOnUse() {
        KeycloakStaffUsers users = users(" ");

        assertThatExceptionOfType(KeycloakUnavailableException.class)
                .isThrownBy(() -> users.findOrCreateDisabled(EMAIL)).withMessageContaining("staff-client-secret");
        assertThat(requests).isEmpty();
    }

    private KeycloakStaffUsers users(String secret) {
        IamSecurityProperties security = new IamSecurityProperties();
        security.setStaff(new RealmProperties(
                "http://localhost:" + server.getAddress().getPort() + "/realms/mercato-staff", "mercato-staff"));
        return new KeycloakStaffUsers(JsonMapper.builder().build(), security,
                new KeycloakSyncProperties(false, "mercato-iam-sync", null, secret, Duration.ofMillis(500), null));
    }
}
