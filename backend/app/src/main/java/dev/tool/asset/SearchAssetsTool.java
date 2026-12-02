package dev.tool.asset;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.JsonParser;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;
import org.springframework.ai.tool.annotation.ToolParam;
import java.util.List;

/** 列出环境资产。 */
@Component
public final class SearchAssetsTool implements ToolCallback {
    private static final String NAME = "search_assets";
    private static final String DESCRIPTION = "列出环境资产。个人可用清单传 QUERYABLE，整个目录传 ALL；assetTypes 可选 METRIC、DIMENSION、DATASET。续页原样传回 nextCursor 及筛选条件。";

    private record Input(@ToolParam(required = false) List<String> assetTypes, @ToolParam(required = false) String keyword,
                         @ToolParam(required = false) String access, @ToolParam(required = false) Integer limit,
                         @ToolParam(required = false) String cursor) { }

    private static final ToolDefinition DEFINITION = ToolDefinition.builder()
            .name(NAME).description(DESCRIPTION).inputSchema(JsonSchemaGenerator.generateForType(Input.class)).build();

    private final MetricPlatformClient metricPlatformClient;

    SearchAssetsTool(MetricPlatformClient metricPlatformClient) {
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
