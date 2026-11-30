package com.parcelplus.shipment.events;

import com.networknt.schema.Error;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/**
 * Contract test for the event schemas. Every file in contracts/examples/ must be valid against the
 * schema with the same base name in contracts/events/ (shipment-created.v1.json is checked against
 * shipment-created.v1.schema.json), and the schemas must reject typical producer mistakes.
 * Surefire runs tests with the module directory as working directory.
 */
class EventSchemaTest {

    private static final Path CONTRACTS = Path.of("../../contracts");
    private static final Path EXAMPLES = CONTRACTS.resolve("examples");
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    static Stream<String> exampleFiles() throws IOException {
        try (Stream<Path> files = Files.list(EXAMPLES)) {
            return files.map(p -> p.getFileName().toString())
                    .filter(name -> name.endsWith(".json"))
                    .sorted()
                    .toList().stream();
        }
    }

    private static Schema schemaFor(String exampleFile) throws IOException {
        return ContractSchemas.load(exampleFile.replaceFirst("\\.json$", ".schema.json"));
    }

    private static ObjectNode example(String exampleFile) throws IOException {
        return (ObjectNode) MAPPER.readTree(Files.readString(EXAMPLES.resolve(exampleFile)));
    }

    @Test
    void thereIsOneExamplePerEventType() throws IOException {
        assertThat(exampleFiles()).containsExactly(
                "shipment-created.v1.json", "shipment-status-changed.v1.json");
    }

    // Why ContractSchemas switches format assertions on: in JSON Schema 2020-12 "format" is only an annotation
    // by default, so a validator with default settings accepts any string as a uuid or a date-time.
    @Test
    void formatsAreOnlyEnforcedWhenAssertionsAreEnabledExplicitly() throws IOException {
        ObjectNode badFormats = example("shipment-created.v1.json").deepCopy();
        badFormats.put("eventId", "abc");
        badFormats.put("occurredAt", "yesterday");

        Schema defaultSettings;
        try (InputStream in = Files.newInputStream(CONTRACTS.resolve("events/shipment-created.v1.schema.json"))) {
            defaultSettings = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(in, InputFormat.JSON);
        }

        assertThat(defaultSettings.validate((JsonNode) badFormats))
                .as("default settings silently accept bad formats").isEmpty();
        assertThat(ContractSchemas.load("shipment-created.v1.schema.json").validate((JsonNode) badFormats))
                .as("with format assertions enabled").hasSize(2);
    }

    @ParameterizedTest
    @MethodSource("exampleFiles")
    void exampleIsValidAgainstItsSchema(String exampleFile) throws IOException {
        List<Error> errors = schemaFor(exampleFile).validate(example(exampleFile));

        assertThat(errors).as("errors for %s", exampleFile).isEmpty();
    }

    static Stream<Arguments> invalidVariants() {
        String created = "shipment-created.v1.json";
        String changed = "shipment-status-changed.v1.json";
        return Stream.of(
                arguments("unknown top-level field", changed, (Consumer<ObjectNode>) n -> n.put("extra", 1)),
                arguments("unknown payload field", changed, (Consumer<ObjectNode>) n -> payload(n).put("extra", 1)),
                arguments("missing payload", changed, (Consumer<ObjectNode>) n -> n.remove("payload")),
                arguments("missing eventId", created, (Consumer<ObjectNode>) n -> n.remove("eventId")),
                arguments("eventId not a uuid", created, (Consumer<ObjectNode>) n -> n.put("eventId", "abc")),
                arguments("occurredAt not a date-time", created, (Consumer<ObjectNode>) n -> n.put("occurredAt", "yesterday")),
                arguments("wrong eventType", changed, (Consumer<ObjectNode>) n -> n.put("eventType", "ShipmentCreated")),
                arguments("schemaVersion 2", created, (Consumer<ObjectNode>) n -> n.put("schemaVersion", 2)),
                arguments("created with sequence 1", created, (Consumer<ObjectNode>) n -> n.put("sequence", 1)),
                arguments("status changed with sequence 0", changed, (Consumer<ObjectNode>) n -> n.put("sequence", 0)),
                arguments("hub code too short", created, (Consumer<ObjectNode>) n -> payload(n).put("originHub", "HUB-1")),
                arguments("lowercase tracking code", created, (Consumer<ObjectNode>) n -> payload(n).put("trackingCode", "pp3f9a01c7be")),
                arguments("unknown service level", created, (Consumer<ObjectNode>) n -> payload(n).put("serviceLevel", "OVERNIGHT")),
                arguments("unknown status", changed, (Consumer<ObjectNode>) n -> payload(n).put("status", "TELEPORTED")),
                arguments("hubCode missing from status change", changed, (Consumer<ObjectNode>) n -> payload(n).remove("hubCode")));
    }

    private static ObjectNode payload(ObjectNode event) {
        return (ObjectNode) event.get("payload");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidVariants")
    void schemaRejectsInvalidEvent(String description, String exampleFile, Consumer<ObjectNode> breakIt)
            throws IOException {
        ObjectNode event = example(exampleFile).deepCopy();
        breakIt.accept(event);

        List<Error> errors = schemaFor(exampleFile).validate((JsonNode) event);

        assertThat(errors).as(description).isNotEmpty();
    }
}
