package com.dataagent.tool;

import com.dataagent.model.git.GitListArguments;
import com.dataagent.model.memory.MemorySearchArguments;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator.SchemaOption;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class ToolSchemaGeneratorTest {
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void supplementsMultipleFieldsWithoutReplacingAnnotations() {
        JsonNode base = json.readTree(JsonSchemaGenerator.generateForType(GitListArguments.class));
        JsonNode schema = json.readTree(ToolSchemaGenerator.generateForType(GitListArguments.class, Map.of(
                "path", Map.of("description", "当前目录", "enum", List.of("models", "macros")),
                "offset", Map.of("default", 0))));

        assertEquals(base.at("/properties/path/description").asString() + "\n当前目录",
                schema.at("/properties/path/description").asString());
        assertEquals(List.of("models", "macros"), List.of(json.treeToValue(schema.at("/properties/path/enum"), String[].class)));
        assertEquals(0, schema.at("/properties/offset/default").asInt());
        assertEquals(base.get("required"), schema.get("required"));
        assertFalse(schema.get("additionalProperties").asBoolean());
        assertEquals(base, json.readTree(JsonSchemaGenerator.generateForType(GitListArguments.class)));
    }

    @Test
    void supplementsArrayItemsIndependentlyForEachCall() {
        for (String tag : List.of("私有\n\"甲\"", "乙")) {
            JsonNode schema = json.readTree(ToolSchemaGenerator.generateForType(MemorySearchArguments.class,
                    Map.of("tags", Map.of("items", Map.of("enum", List.of(tag))))));
            JsonNode items = schema.at("/properties/tags/items");
            assertEquals("string", items.get("type").asString());
            assertTrue(tag.matches(items.get("pattern").asString()));
            assertEquals(List.of(tag), List.of(json.treeToValue(items.get("enum"), String[].class)));
        }
    }

    @Test
    void retainsSpringOptionsAndVoidSchema() {
        SchemaOption[] options = {SchemaOption.UPPER_CASE_TYPE_VALUES, SchemaOption.ALLOW_ADDITIONAL_PROPERTIES_BY_DEFAULT};
        JsonNode expected = json.readTree(JsonSchemaGenerator.generateForType(GitListArguments.class, options));
        JsonNode actual = json.readTree(ToolSchemaGenerator.generateForType(GitListArguments.class,
                Map.of("path", Map.of("enum", List.of("models"))), options));
        assertEquals("models", actual.at("/properties/path/enum/0").asString());
        actual.at("/properties/path").asObject().remove("enum");
        assertEquals(expected, actual);
        assertEquals(json.readTree(JsonSchemaGenerator.generateForType(Void.class)),
                json.readTree(ToolSchemaGenerator.generateForType(Void.class)));
    }

    @Test
    void rejectsUndeclaredFields() {
        assertThrows(IllegalArgumentException.class, () -> ToolSchemaGenerator.generateForType(GitListArguments.class,
                Map.of("brnach", Map.of("description", "分支"))));
    }
}
