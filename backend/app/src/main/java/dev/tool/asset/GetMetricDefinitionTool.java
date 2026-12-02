package dev.tool.asset;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.JsonParser;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;

/** 按 resourceId 读取指标定义。 */
@Component
public final class GetMetricDefinitionTool implements ToolCallback {
    private static final String NAME = "get_metric_definition";
    private static final String DESCRIPTION = "按 resourceId 读取指标定义。";

    private record Input(String resourceId) { }

    private static final ToolDefinition DEFINITION = ToolDefinition.builder()
            .name(NAME).description(DESCRIPTION).inputSchema(JsonSchemaGenerator.generateForType(Input.class)).build();

    private final MetricPlatformClient metricPlatformClient;

    GetMetricDefinitionTool(MetricPlatformClient metricPlatformClient) {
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
