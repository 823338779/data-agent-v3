package com.dataagent.tool.workflow;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 在当前聊天 Run 中启动一个已注册的工作流。 */
public final class StartWorkflowTool implements ToolCallback {
    public static final String NAME = "startWorkFlow";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final Set<String> workflowNames;
    private final ToolDefinition definition;

    public StartWorkflowTool(Map<String, String> descriptions) {
        Map<String, String> workflows = new TreeMap<>(descriptions);
        this.workflowNames = Set.copyOf(workflows.keySet());
        StringBuilder usage = new StringBuilder("根据用户意图选择下面用途匹配的工作流，选择后调用此工具。没有匹配项时继续普通对话。");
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
        throw new UnsupportedOperationException("startWorkFlow 由 ToolBatchExecutor 直接处理");
    }

    /** 验证声明的工作流目录，运行时负责绑定当前 Run 并移交控制。 */
    public WorkflowSelection parseSelection(String arguments) {
        JsonNode input;
        try {
            input = JSON.readTree(arguments);
        } catch (JacksonException failure) {
            throw new IllegalArgumentException("工作流参数格式无效", failure);
        }
        JsonNode workflow = input.path("workflow");
        JsonNode request = input.path("request");
        if (!workflow.isString() || !workflowNames.contains(workflow.asString())) {
            throw new IllegalArgumentException("请选择已注册的工作流");
        }
        if (!request.isString() || request.asString().isBlank()) {
            throw new IllegalArgumentException("工作流请求不能为空");
        }
        return new WorkflowSelection(workflow.asString(), request.asString());
    }

    public record WorkflowSelection(String workflow, String request) {}
}
