package dev.tool.asset;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.JsonParser;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;
import java.util.List;

/** 列出一个或多个指标可用的维度。 */
@Component
public final class ListMetricDimensionsTool implements ToolCallback {
    private static final String NAME = "list_metric_dimensions";
    private static final String DESCRIPTION = "列出一个或多个指标可用的维度。metrics 传指标的 queryName 列表。";

    private record Input(List<String> metrics) { }

    private static final ToolDefinition DEFINITION = ToolDefinition.builder()
            .name(NAME).description(DESCRIPTION).inputSchema(JsonSchemaGenerator.generateForType(Input.class)).build();

    private final MetricPlatformClient metricPlatformClient;

    ListMetricDimensionsTool(MetricPlatformClient metricPlatformClient) {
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
