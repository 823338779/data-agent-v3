package com.dataagent.tool.metric;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static com.dataagent.tool.metric.DeployedQueryClient.JSON_MAPPER;

/** 取出能按原类型绑定的字段，其余原值留给 SQL 校验或指标平台处理。 */
final class QueryArgumentReader {
    private final ObjectNode fields;

    QueryArgumentReader(String json, ToolDefinition tool) {
        try {
            fields = JSON_MAPPER.readValue(json, ObjectNode.class);
        } catch (JacksonException invalid) {
            throw invalidArguments(tool);
        }
        if (fields == null) throw invalidArguments(tool);
    }

    private static ToolExecutionException invalidArguments(ToolDefinition tool) {
        return new ToolExecutionException(tool, new IllegalArgumentException("查询参数须为 JSON 对象。"));
    }

    String takeText(String name) {
        return fields.path(name).isString() ? fields.remove(name).asString() : null;
    }

    Integer takeLimit() {
        JsonNode limit = fields.path("limit");
        return limit.isIntegralNumber() && limit.canConvertToInt() ? fields.remove("limit").intValue() : null;
    }

    // 平台扩展或类型不匹配的列表仍按原值转发，避免丢失字段或提前替平台拒绝请求。
    <T> List<T> takeList(String field, Class<T> itemType) {
        JsonNode items = fields.path(field);
        if (!items.isArray()) return null;
        List<T> values;
        try {
            values = items.valueStream().map(item -> JSON_MAPPER.treeToValue(item, itemType)).toList();
        } catch (JacksonException mismatch) {
            return null;
        }
        if (!items.equals(JSON_MAPPER.valueToTree(values))) return null;
        fields.remove(field);
        return values;
    }

    Map<String, JsonNode> remainingFields() {
        Map<String, JsonNode> remaining = new LinkedHashMap<>();
        fields.properties().forEach(entry -> remaining.put(entry.getKey(), entry.getValue()));
        return remaining;
    }
}
