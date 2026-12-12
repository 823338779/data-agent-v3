package com.dataagent.model.metric;

import java.util.Map;
import tools.jackson.databind.JsonNode;

/** unboundFields 保留未知字段、显式 null 和类型不符的值，供本地校验区分缺省参数。 */
public record QuerySqlArguments(
        String environmentId,
        String expectedBuildId,
        String sql,
        String mode,
        Integer limit,
        Map<String, JsonNode> unboundFields) {}
