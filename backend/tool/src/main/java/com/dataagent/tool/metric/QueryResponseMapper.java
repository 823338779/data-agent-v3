package com.dataagent.tool.metric;

import com.dataagent.model.metric.QueryColumn;
import com.dataagent.model.metric.QueryMetricsResponse;
import com.dataagent.model.metric.QueryScope;
import com.dataagent.model.metric.QuerySqlResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** 从平台回执中取出已知字段，显式 null 和平台扩展字段保留在原层级。 */
final class QueryResponseMapper {
    private QueryResponseMapper() {}

    static QuerySqlResponse sql(ObjectNode result) {
        return new QuerySqlResponse(takeText(result, "buildId"), takeText(result, "commitSha"),
                takeColumns(result), takeRows(result), takeTruncated(result), extensions(result));
    }

    static QueryMetricsResponse metrics(ObjectNode result, QueryScope scope) {
        result.remove("scope");
        return new QueryMetricsResponse(takeText(result, "buildId"), takeText(result, "commitSha"),
                takeColumns(result), takeRows(result), takeTruncated(result), takeText(result, "sql"),
                result.remove("normalizedTimeRange"), takeText(result, "businessTimezone"), scope, extensions(result));
    }

    private static String takeText(ObjectNode result, String field) {
        return result.path(field).isString() ? result.remove(field).asString() : null;
    }

    private static Boolean takeTruncated(ObjectNode result) {
        return result.path("resultTruncated").isBoolean() ? result.remove("resultTruncated").booleanValue() : null;
    }

    private static List<QueryColumn> takeColumns(ObjectNode result) {
        JsonNode columns = result.path("columns");
        if (!columns.isArray() || !columns.valueStream().allMatch(JsonNode::isObject)) return null;
        result.remove("columns");
        return columns.valueStream().map(node -> {
            ObjectNode column = (ObjectNode) node;
            return new QueryColumn(takeText(column, "name"), takeText(column, "type"), extensions(column));
        }).toList();
    }

    private static List<List<JsonNode>> takeRows(ObjectNode result) {
        JsonNode rows = result.path("rows");
        if (!rows.isArray() || !rows.valueStream().allMatch(JsonNode::isArray)) return null;
        result.remove("rows");
        return rows.valueStream().map(row -> row.valueStream().toList()).toList();
    }

    private static Map<String, JsonNode> extensions(ObjectNode remaining) {
        Map<String, JsonNode> extensions = new LinkedHashMap<>();
        remaining.properties().forEach(entry -> extensions.put(entry.getKey(), entry.getValue()));
        return extensions;
    }
}
