package com.dataagent.tool.workflow;

import com.dataagent.model.tool.BatchControlTool;
import com.dataagent.model.tool.WorkflowHandoffResult;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import lombok.Getter;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 在当前聊天 Run 中启动一个已注册的工作流。 */
public final class StartWorkflowTool implements BatchControlTool {
    public static final String NAME = "startWorkFlow";
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private final Set<String> workflowNames;
    @Getter
    private final ToolDefinition toolDefinition;

    public StartWorkflowTool(Map<String, String> workflowDescriptionsByName) {
        Map<String, String> sortedWorkflowDescriptionsByName = new TreeMap<>(workflowDescriptionsByName);
        this.workflowNames = Set.copyOf(sortedWorkflowDescriptionsByName.keySet());
        StringBuilder usage = new StringBuilder("根据用户意图选择下面用途匹配的工作流，选择后调用此工具。没有匹配项时继续普通对话。");
        sortedWorkflowDescriptionsByName.forEach((name, description) -> usage.append("\n- ").append(name).append(" — ").append(description));
        String inputSchemaJson = """
                {"type":"object","properties":{
                  "workflow":{"type":"string","enum":%s},
                  "request":{"type":"string","description":"用户的原始需求和对话中已确认的上下文"}
                },"required":["workflow","request"],"additionalProperties":false}
                """.formatted(JSON_MAPPER.writeValueAsString(sortedWorkflowDescriptionsByName.keySet()));
        this.toolDefinition = ToolDefinition.builder().name(NAME)
                .description(usage.toString())
                .inputSchema(inputSchemaJson).build();
    }

    @Override
    public WorkflowHandoffResult execute(ToolCall call) {
        JsonNode input;
        try {
            input = JSON_MAPPER.readTree(call.arguments());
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
        return new WorkflowHandoffResult(workflow.asString(), request.asString());
    }

}
