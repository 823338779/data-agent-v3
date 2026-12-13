package com.dataagent.tool;

import java.lang.reflect.Type;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator.SchemaOption;
import org.springframework.util.Assert;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 在 Spring AI 生成的工具参数定义上补充本次调用的字段信息。 */
public final class ToolSchemaGenerator {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Map<Type, JsonNode> DEFAULT_SCHEMAS = new ConcurrentHashMap<>();

    private ToolSchemaGenerator() {}

    private static JsonNode defaultSchema(Type type) {
        Assert.notNull(type, "type cannot be null");
        return DEFAULT_SCHEMAS.computeIfAbsent(type, key -> JSON.readTree(JsonSchemaGenerator.generateForType(key)));
    }

    public static boolean hasField(Type type, String name) {
        return defaultSchema(type).path("properties").has(name);
    }

    public static String generateForType(Type type, SchemaOption... options) {
        return generateForType(type, Map.of(), options);
    }

    /** 外层键为参数名，内层为 JSON Schema 属性。说明追加到原文，嵌套对象逐项合并。 */
    public static String generateForType(Type type, Map<String, ? extends Map<String, ?>> fields, SchemaOption... options) {
        // 只缓存默认选项生成的基础定义。用户目录只写入本次调用的副本。
        JsonNode schema = options.length == 0
                ? defaultSchema(type).deepCopy()
                : JSON.readTree(JsonSchemaGenerator.generateForType(type, options));
        JsonNode properties = schema.path("properties");
        fields.forEach((name, additions) -> {
            Assert.isTrue(properties.has(name), () -> "工具参数不存在：" + name);
            supplement(properties.get(name).asObject(), JSON.valueToTree(additions));
        });
        return schema.toPrettyString();
    }

    private static void supplement(ObjectNode field, JsonNode additions) {
        additions.properties().forEach(entry -> {
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            JsonNode original = field.path(key);
            if ("description".equals(key) && original.isString()) {
                field.put(key, original.asString() + "\n" + value.asString());
            } else if (original.isObject() && value.isObject()) {
                supplement(original.asObject(), value);
            } else {
                field.set(key, value);
            }
        });
    }
}
