package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** Each event schema accepts its own example and rejects an event that breaks it. */
class EventContractSchemaTest {

    private final ObjectMapper json = new ObjectMapper();

    @ParameterizedTest
    @EnumSource(ContractSchemas.class)
    void theExampleIsValidAndEveryRequiredFieldIsEnforced(ContractSchemas contract) {
        JsonNode schema = json.readTree(contract.content());
        JsonNode example = schema.path("examples").path(0);
        contract.assertValid(example.toString());

        for (String field : names(schema.path("required"))) {
            ObjectNode broken = (ObjectNode) example.deepCopy();
            broken.remove(field);
            assertThat(contract.errors(broken.toString())).as(field).isNotEmpty();
        }
        for (String field : names(schema.path("properties").path("data").path("required"))) {
            ObjectNode broken = (ObjectNode) example.deepCopy();
            ((ObjectNode) broken.get("data")).remove(field);
            assertThat(contract.errors(broken.toString())).as("data." + field).isNotEmpty();
        }
    }

    @ParameterizedTest
    @EnumSource(ContractSchemas.class)
    void wrongValuesAreRejectedAndUnknownFieldsAreNot(ContractSchemas contract) {
        ObjectNode example = (ObjectNode) json.readTree(contract.content()).path("examples").path(0);

        ObjectNode extended = example.deepCopy();
        extended.put("laterField", 1);
        ((ObjectNode) extended.get("data")).put("laterField", 1);
        contract.assertValid(extended.toString());

        for (String[] wrong : new String[][] {
                {"schemaVersion", "2"},
                {"eventType", "\"mercato.other\""},
                {"eventId", "\"not-a-uuid\""},
                {"occurredAt", "\"2026-12-26T21:45:12+08:00\""}}) {
            ObjectNode broken = example.deepCopy();
            broken.set(wrong[0], json.readTree(wrong[1]));
            assertThat(contract.errors(broken.toString())).as(wrong[0]).isNotEmpty();
        }
    }

    private static List<String> names(JsonNode array) {
        List<String> names = new ArrayList<>();
        array.forEach(name -> names.add(name.stringValue()));
        assertThat(names).isNotEmpty();
        return names;
    }
}
