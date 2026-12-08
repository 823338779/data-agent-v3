package com.dataagent.tool.workflow;

import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiConsumer;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 在当前聊天 Run 中启动一个已注册的工作流。 */
public final class StartWorkflowTool implements ToolCallback {
    public static final String NAME = "startWorkFlow";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final Map<String, String> workflows;
    private final BiConsumer<String, String> start;
    private final ToolDefinition definition;

    public StartWorkflowTool(Map<String, String> descriptions, BiConsumer<String, String> start) {
        this.workflows = new TreeMap<>(descriptions);
        this.start = start;
        StringBuilder usage = new StringBuilder("根据用户意图选择下面用途匹配的工作流，并单独调用此工具。没有匹配项时继续普通对话。");
        workflows.forEach((name, description) -> usage.append("\n- ").append(name).append(" — ").append(description));
        String schema = """
                {"type":"object","properties":{
                  "workflow":{"type":"string","enum":%s},
                  "request":{"type":"string","description":"用户的原始需求和对话中已确认的上下文"}
                },"required":["workflow","request"],"additionalProperties":false}
                """.formatted(JSON.writeValueAsString(workflows.keySet()));
        this.definition = ToolDefinition.builder().name(NAME)
                .description(usage.toString())
                .inputSchema(schema).build();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return definition;
    }

    @Override
    public String call(String arguments) {
        JsonNode input = JSON.readTree(arguments);
        JsonNode workflow = input.path("workflow");
        JsonNode request = input.path("request");
        if (!workflow.isString() || !workflows.containsKey(workflow.asString())) throw new IllegalArgumentException("请选择已注册的工作流");
        if (!request.isString() || request.asString().isBlank()) throw new IllegalArgumentException("工作流请求不能为空");
        start.accept(workflow.asString(), request.asString());
        return workflow.asString();
    }
}
