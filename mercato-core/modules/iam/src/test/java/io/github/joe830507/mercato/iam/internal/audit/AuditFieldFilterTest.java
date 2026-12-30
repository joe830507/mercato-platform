package io.github.joe830507.mercato.iam.internal.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class AuditFieldFilterTest {

    private final AuditFieldFilter filter = new AuditFieldFilter(JsonMapper.builder().build());
    private final List<String> blocked = new ArrayList<>();

    @Test
    void stateKeepsAllowlistedFields() {
        Map<String, Object> state = Map.of(
                "status", "ACTIVE",
                "roleCode", "SUPPORT",
                "scopeType", "PLATFORM",
                "scopeId", "*",
                "permissionCodes", List.of("order:read"),
                "version", 3
        );

        assertThat(filter.filterState(state, blocked)).isEqualTo(state);
        assertThat(blocked).isEmpty();
    }

    @Test
    void stateDropsOtherFieldsWithoutReportingThemAsSensitive() {
        Map<String, Object> state = Map.of("status", "ACTIVE", "email", "someone@example.test", "displayName", "Someone");

        assertThat(filter.filterState(state, blocked)).isEqualTo(Map.of("status", "ACTIVE"));
        assertThat(blocked).isEmpty();
    }

    @Test
    void stateReportsSensitiveFields() {
        assertThat(filter.filterState(Map.of("status", "ACTIVE", "password", "x"), blocked))
                .isEqualTo(Map.of("status", "ACTIVE"));
        assertThat(blocked).containsExactly("password");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "password", "passwordHash", "PASSWORD", "access_token", "refreshToken", "clientSecret", "Set-Cookie",
            "Authorization", "pass\u0000word", "pass-word", "TOTP", "otp_code", "recovery.codes", "card number", "CVV", "cvc2"
    })
    void metadataDropsSensitiveNames(String name) {
        assertThat(filter.filterMetadata(Map.of(name, "x", "topic", "orders"), blocked))
                .isEqualTo(Map.of("topic", "orders"));
        assertThat(blocked).hasSize(1);
    }

    @Test
    void metadataKeepsTheInitialCredentialFlag() {
        assertThat(filter.filterMetadata(Map.of("initialCredential", true), blocked))
                .isEqualTo(Map.of("initialCredential", true));
        assertThat(blocked).isEmpty();
    }

    @Test
    void metadataTextRedactsTokensButKeepsNumbersAndLineBreaks() {
        Map<String, Object> metadata = Map.of(
                "path", "/x/eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2ln/y",
                "headers", List.of("bearer abc.def", "Basic plan"),
                "text", "4111111111111111\nnext"
        );

        assertThat(filter.filterMetadata(metadata, blocked)).isEqualTo(Map.of(
                "path", "/x/[REDACTED]/y",
                "headers", List.of("bearer [REDACTED]", "Basic plan"),
                "text", "4111111111111111\nnext"
        ));
        assertThat(blocked).containsExactlyInAnyOrder("path", "headers");
    }

    @Test
    void metadataIsCheckedInsideObjectsCollectionsArraysAndBeans() {
        record Credentials(String user, String secret) {
        }
        Map<String, Object> metadata = Map.of(
                "object", Map.of("token", "x", "kept", 1),
                "list", List.of(Map.of("cookie", "x")),
                "set", Set.of(Map.of("password", "x")),
                "array", new Object[]{Map.of("authorization", "x")},
                "bean", new Credentials("u", "x")
        );

        assertThat(filter.filterMetadata(metadata, blocked)).isEqualTo(Map.of(
                "object", Map.of("kept", 1),
                "list", List.of(Map.of()),
                "set", List.of(Map.of()),
                "array", List.of(Map.of()),
                "bean", Map.of("user", "u")
        ));
        assertThat(blocked).containsExactlyInAnyOrder("token", "cookie", "password", "authorization", "secret");
    }

    @Test
    void stripsNulFromValuesAndKeepsNull() {
        assertThat(filter.filterMetadata(Map.of("a", "x\u0000y"), blocked)).isEqualTo(Map.of("a", "xy"));
        assertThat(filter.filterMetadata(null, blocked)).isNull();
        assertThat(filter.filterState(null, blocked)).isNull();
    }
}
