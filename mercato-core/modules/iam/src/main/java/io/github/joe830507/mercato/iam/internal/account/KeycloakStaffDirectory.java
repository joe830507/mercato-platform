package io.github.joe830507.mercato.iam.internal.account;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

/**
 * Reads the staff realm through the Keycloak Admin API. Tokens and Admin calls must use the same host name as
 * the issuer, or Keycloak rejects the token's audience.
 */
class KeycloakStaffDirectory {

    private static final int PAGE_SIZE = 100;
    private static final String REALMS_PATH = "/realms/";

    /**
     * @param realmRoles effective realm roles, so roles inherited through groups or other roles are included,
     *                   as they are in a token
     */
    record StaffUser(String id, String email, String displayName, boolean enabled, Set<String> realmRoles) {
    }

    private record UserRepresentation(String id, String email, String firstName, String lastName, boolean enabled) {
    }

    private record RoleRepresentation(String name) {
    }

    private final RestClient http;
    private final String issuerUri;
    private final String adminUri;
    private final String clientId;
    private final String clientSecret;

    KeycloakStaffDirectory(String issuerUri, String clientId, String clientSecret) {
        int realms = issuerUri.lastIndexOf(REALMS_PATH);
        if (realms < 0) {
            throw new IllegalStateException("The staff issuer URI must look like <host>/realms/<realm>");
        }
        if (clientId == null || clientId.isBlank() || clientSecret == null || clientSecret.isBlank()) {
            throw new IllegalStateException(
                    "mercato.iam.staff-import.client-id and client-secret are required for the staff import");
        }
        this.issuerUri = issuerUri;
        this.adminUri = issuerUri.substring(0, realms) + "/admin" + issuerUri.substring(realms);
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(5));
        requestFactory.setReadTimeout(Duration.ofSeconds(5));
        this.http = RestClient.builder().requestFactory(requestFactory).build();
    }

    /**
     * Reads every user before returning, so a Keycloak failure stops the import before anything is written.
     * Keycloak leaves service accounts out of this list.
     */
    List<StaffUser> findAll() {
        List<StaffUser> users = new ArrayList<>();
        UserRepresentation[] page;
        int first = 0;
        do {
            // A token lives 270 seconds, so each page gets its own.
            String token = fetchToken();
            page = get(token, UserRepresentation[].class,
                    "/users?briefRepresentation=true&first={first}&max={max}", first, PAGE_SIZE);
            for (UserRepresentation user : page) {
                RoleRepresentation[] roles = get(token, RoleRepresentation[].class,
                        "/users/{id}/role-mappings/realm/composite", user.id());
                users.add(new StaffUser(
                        user.id(),
                        user.email(),
                        displayName(user),
                        user.enabled(),
                        Arrays.stream(roles).map(RoleRepresentation::name).collect(Collectors.toUnmodifiableSet())
                ));
            }
            first += PAGE_SIZE;
        } while (page.length == PAGE_SIZE);
        return users;
    }

    private <T> T get(String token, Class<T> type, String path, Object... variables) {
        T body = http.get()
                .uri(adminUri + path, variables)
                .headers(headers -> headers.setBearerAuth(token))
                .retrieve()
                .body(type);
        if (body == null) {
            throw new IllegalStateException("Keycloak returned an empty response");
        }
        return body;
    }

    private String fetchToken() {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "client_credentials");
        form.add("client_id", clientId);
        form.add("client_secret", clientSecret);
        Map<?, ?> body = http.post()
                .uri(issuerUri + "/protocol/openid-connect/token")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form)
                .retrieve()
                .body(Map.class);
        if (body == null || !(body.get("access_token") instanceof String token)) {
            throw new IllegalStateException("Keycloak returned no access token");
        }
        return token;
    }

    private static String displayName(UserRepresentation user) {
        String name = ((user.firstName() == null ? "" : user.firstName()) + " "
                + (user.lastName() == null ? "" : user.lastName())).strip();
        return name.isEmpty() ? null : name;
    }
}
