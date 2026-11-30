package com.parcelplus.shipment.events;

import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.SpecificationVersion;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Loads the event schemas from contracts/events/. Tests run with the module directory as working directory. */
public final class ContractSchemas {

    private static final Path EVENTS = Path.of("../../contracts/events");

    // JSON Schema treats "format" as a hint unless assertions are switched on. We want uuid and date-time enforced.
    private static final SchemaRegistry REGISTRY = SchemaRegistry.withDefaultDialect(
            SpecificationVersion.DRAFT_2020_12,
            builder -> builder.schemaRegistryConfig(
                    SchemaRegistryConfig.builder().formatAssertionsEnabled(true).build()));

    private ContractSchemas() { }

    public static Schema load(String schemaFileName) throws IOException {
        Path path = EVENTS.resolve(schemaFileName);
        assertThat(path).as("schema file %s", schemaFileName).exists();
        try (InputStream in = Files.newInputStream(path)) {
            return REGISTRY.getSchema(in, InputFormat.JSON);
        }
    }
}
