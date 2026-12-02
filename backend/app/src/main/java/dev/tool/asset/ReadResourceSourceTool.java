package dev.tool.asset;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.JsonParser;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;
import org.springframework.ai.tool.annotation.ToolParam;

/** 按 resourceId 读取资源源码。 */
@Component
public final class ReadResourceSourceTool implements ToolCallback {
    private static final String NAME = "read_resource_source";
    private static final String DESCRIPTION = "按 resourceId 读取资源源码。续页使用上次返回的偏移。";

    private record Input(String resourceId, @ToolParam(required = false) Integer offset) { }

    private static final ToolDefinition DEFINITION = ToolDefinition.builder()
            .name(NAME).description(DESCRIPTION).inputSchema(JsonSchemaGenerator.generateForType(Input.class)).build();

    private final MetricPlatformClient metricPlatformClient;

    ReadResourceSourceTool(MetricPlatformClient metricPlatformClient) {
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
