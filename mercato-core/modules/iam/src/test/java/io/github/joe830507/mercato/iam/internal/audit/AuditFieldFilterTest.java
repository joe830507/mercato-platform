package io.github.joe830507.mercato.iam.internal.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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

        assertThat(filter.filterState("account", state, blocked)).isEqualTo(state);
        assertThat(blocked).isEmpty();
    }

    @Test
    void stateDropsOtherFieldsWithoutReportingThemAsSensitive() {
        Map<String, Object> state = Map.of("status", "ACTIVE", "email", "someone@example.test", "displayName", "Someone");

        assertThat(filter.filterState("account", state, blocked)).isEqualTo(Map.of("status", "ACTIVE"));
        assertThat(blocked).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "product  | status version sellerId categoryId title brand imageCount skuCount",
            "sku      | status version skuCode specName priceMinor currency priceVersion imageUrl",
            "category | name parentId version"
    })
    void catalogStatesKeepTheirOwnFields(String resourceType, String fields) {
        Map<String, Object> allowed = new LinkedHashMap<>();
        List.of(fields.split(" ")).forEach(name -> allowed.put(name, "x"));
        Map<String, Object> state = new LinkedHashMap<>(allowed);
        // Not in any list, or only in IAM's.
        List.of("description", "images", "email", "roleCode").forEach(name -> state.put(name, "x"));

        assertThat(filter.filterState(resourceType, state, blocked)).isEqualTo(allowed);
        assertThat(blocked).isEmpty();
    }

    @Test
    void stockQuantitiesAreOnlyAllowedInStockStates() {
        Map<String, Object> quantities = Map.of("availableQty", 0, "reservedQty", 3);
        Map<String, Object> state = new LinkedHashMap<>(quantities);
        state.put("status", "ACTIVE");
        state.put("sellerId", "seller-1");
        state.put("delta", -2);

        assertThat(filter.filterState("stock", state, blocked)).isEqualTo(quantities);
        assertThat(filter.filterState("account", quantities, blocked)).isEmpty();
        assertThat(filter.filterState("product", quantities, blocked)).isEmpty();
        assertThat(blocked).isEmpty();
    }

    @Test
    void paymentStatesKeepOnlyTheirResourceFieldsAndMetadataDropsSecrets() {
        Map<String, Object> state = Map.of(
                "status", "SUCCESS", "attemptCount", 2, "settlementMethod", "MANUAL",
                "externalReferenceNo", "REF-1", "targetDate", "2026-01-01", "resolved", true, "version", 1);
        assertThat(filter.filterState("refund", state, blocked)).isEqualTo(Map.of(
                "status", "SUCCESS", "attemptCount", 2, "settlementMethod", "MANUAL", "externalReferenceNo", "REF-1"));
        assertThat(filter.filterState("reconciliation_run", state, blocked))
                .isEqualTo(Map.of("status", "SUCCESS", "targetDate", "2026-01-01"));
        assertThat(filter.filterState("reconciliation_discrepancy", state, blocked))
                .isEqualTo(Map.of("resolved", true));

        Map<String, Object> metadata = Map.of(
                "checkoutId", "c1", "paymentId", "p1", "providerCheck", "CHECKED",
                "reportId", "r1", "type", "MISMATCH", "targetDate", "2026-01-01",
                "code", "CONFLICT", "currentStatus", "FAILED");
        Map<String, Object> input = new java.util.HashMap<>(metadata);
        input.put("providerToken", "secret");
        assertThat(filter.filterMetadata(input, blocked)).isEqualTo(metadata);
    }

    @Test
    void orderStatesExcludePersonalDataAndKeepShippingFieldsOnlyForOrders() {
        Map<String, Object> shipping = Map.of("carrier", "POST", "trackingNumber", "TRACK-1");
        Map<String, Object> state = new LinkedHashMap<>(shipping);
        state.put("status", "SHIPPED");
        state.put("version", 3);
        state.put("recipientName", "Someone");
        state.put("shippingAddress", "Somewhere");
        state.put("orderNo", "ORD-1");
        state.put("roleCode", "BUYER");

        assertThat(filter.filterState("order", state, blocked)).isEqualTo(Map.of(
                "status", "SHIPPED", "version", 3, "carrier", "POST", "trackingNumber", "TRACK-1"));
        assertThat(filter.filterState("account", shipping, blocked)).isEmpty();
        assertThat(filter.filterState("product", shipping, blocked)).isEmpty();
        assertThat(blocked).isEmpty();
    }

    @Test
    void catalogFieldsAreNotAllowedInOtherStates() {
        Map<String, Object> state = Map.of("status", "ACTIVE", "name", "Someone", "title", "x", "sellerId", "x");

        assertThat(filter.filterState("account", state, blocked)).isEqualTo(Map.of("status", "ACTIVE"));
    }

    @Test
    void stateReportsSensitiveFields() {
        assertThat(filter.filterState("account", Map.of("status", "ACTIVE", "password", "x"), blocked))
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
        assertThat(filter.filterState("account", null, blocked)).isNull();
    }
}
