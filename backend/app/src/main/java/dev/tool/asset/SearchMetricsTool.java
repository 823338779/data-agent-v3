package dev.tool.asset;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.JsonParser;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;
import org.springframework.ai.tool.annotation.ToolParam;

/** 按关键词查找指标。 */
@Component
public final class SearchMetricsTool implements ToolCallback {
    private static final String NAME = "search_metrics";
    private static final String DESCRIPTION = "按关键词查找指标。续页使用相同关键词及上一页的 nextCursor。";

    private record Input(String keyword, @ToolParam(required = false) Integer limit, @ToolParam(required = false) String cursor) { }

    private static final ToolDefinition DEFINITION = ToolDefinition.builder()
            .name(NAME).description(DESCRIPTION).inputSchema(JsonSchemaGenerator.generateForType(Input.class)).build();

    private final MetricPlatformClient metricPlatformClient;

    SearchMetricsTool(MetricPlatformClient metricPlatformClient) {
        this.metricPlatformClient = metricPlatformClient;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return DEFINITION;
    }

    @Override
    public String call(String toolInput) {
        return call(toolInput, null);
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        Input input = JsonParser.fromJson(toolInput, Input.class);
        return metricPlatformClient.call(NAME, input, toolContext);
    }
}
