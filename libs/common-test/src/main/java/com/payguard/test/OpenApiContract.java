package com.payguard.test;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import com.networknt.schema.oas.OpenApi31;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Contract checks against the OpenAPI 3.1 specs in contracts/openapi (copied to test resources
 * under openapi/). Provider tests validate what a service RETURNS; consumer tests validate what
 * a client SENDS and what its stubs return. Both sides bind to the same file, so the spec is
 * the contract (ADR-0017).
 */
public final class OpenApiContract {

    private static final JsonSchemaFactory FACTORY = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012,
            builder -> builder.metaSchema(OpenApi31.getInstance()).defaultMetaSchemaIri(OpenApi31.getInstance().getIri()));

    private OpenApiContract() {}

    /**
     * @param spec       path under openapi/, e.g. "internal/fraud-internal-v1.yaml"
     * @param schemaName a name under #/components/schemas
     */
    public static void assertMatches(String spec, String schemaName, JsonNode instance) {
        validate(spec, "/components/schemas/" + schemaName, schemaName, instance);
    }

    /**
     * Validates against a response schema declared inline under a path, e.g.
     * ("internal/merchant-internal-v1.yaml", "/internal/v1/api-keys/{key_id}/credentials", "get", 200).
     */
    public static void assertResponse(String spec, String path, String method, int status, JsonNode instance) {
        String escapedPath = path.replace("~", "~0").replace("/", "~1").replace("{", "%7B").replace("}", "%7D");
        validate(spec, "/paths/" + escapedPath + "/" + method + "/responses/" + status + "/content/application~1json/schema",
                method.toUpperCase() + " " + path + " " + status, instance);
    }

    private static void validate(String spec, String pointer, String label, JsonNode instance) {
        String schemaName = label;
        JsonSchema schema = FACTORY.getSchema(SchemaLocation.of("classpath:openapi/" + spec + "#" + pointer));
        Set<ValidationMessage> errors = schema.validate(instance);
        if (!errors.isEmpty()) {
            throw new AssertionError("Contract violation against " + spec + "#" + schemaName + ":\n  "
                    + errors.stream().map(ValidationMessage::getMessage).collect(Collectors.joining("\n  "))
                    + "\ninstance: " + instance.toPrettyString());
        }
    }
}
