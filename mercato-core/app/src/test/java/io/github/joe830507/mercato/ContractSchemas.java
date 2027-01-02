package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import com.networknt.schema.Error;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.SpecificationVersion;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** The event contracts of {@code mercato-core/contracts/json-schema}, as both sides of an event must check them. */
enum ContractSchemas {

    ORDER_CREATED("order-created.v1"),
    PAYMENT_REQUEST_REFUND("payment-request-refund.v1"),
    PAYMENT_SUCCEEDED("payment-succeeded.v1"),
    PAYMENT_REFUND_COMPLETED("payment-refund-completed.v1");

    private final String content;
    private final Schema schema;

    ContractSchemas(String name) {
        try {
            // Surefire runs in the module directory.
            content = Files.readString(Path.of("..", "contracts", "json-schema", name + ".schema.json"));
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        SchemaRegistryConfig config = SchemaRegistryConfig.builder().formatAssertionsEnabled(true).build();
        schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12,
                        builder -> builder.schemaRegistryConfig(config))
                .getSchema(content, InputFormat.JSON);
    }

    String content() {
        return content;
    }

    List<Error> errors(String event) {
        return schema.validate(event, InputFormat.JSON);
    }

    void assertValid(String event) {
        assertThat(errors(event)).isEmpty();
    }
}
