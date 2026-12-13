package com.dataagent.model.metric;

import com.dataagent.model.tool.ToolArgumentPatterns;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Map;
import org.springframework.ai.tool.annotation.ToolParam;
import tools.jackson.databind.JsonNode;

/** unboundFields 保留未知字段、显式 null 和类型不符的值，供本地校验区分缺省参数。 */
public record QuerySqlArguments(
        @ToolParam(description = "要查询的已部署数据集所在环境的 UUID，需与当前账号绑定的模型仓库匹配。")
        @Schema(format = "uuid")
        String environmentId,
        @ToolParam(required = false, description = "首次查询省略。续查时填上次回执的 buildId，确保使用同一构建。")
        @Schema(format = "uuid")
        String expectedBuildId,
        @ToolParam(description = "一条非空的只读 StarRocks SELECT，可含 CTE 和 JOIN。按已部署 dbt 模型的实际关系名和输出列编写，最多 65536 个字符。")
        @Schema(pattern = ToolArgumentPatterns.NON_BLANK, maxLength = 65536)
        String sql,
        @ToolParam(required = false, description = "仅支持 PREVIEW，按 limit 预览查询结果。")
        @Schema(allowableValues = "PREVIEW", defaultValue = "PREVIEW")
        String mode,
        @ToolParam(required = false, description = "最多返回的明细行数，默认 1000，范围 1 到 100000。")
        @Schema(minimum = "1", maximum = "100000")
        Integer limit,
        @Schema(hidden = true)
        Map<String, JsonNode> unboundFields) {}
