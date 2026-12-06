package com.metricplatform.runtimeimpl.workflow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/** 工作流 Agent 的人工提问工具，工具结果由用户回复提供。 */
public final class AskUserTool implements ToolCallback {
    public static final String NAME = "ask_user";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ToolDefinition definition;

    public AskUserTool() {
        this("向用户提出一个问题，等待回答后继续当前节点。");
    }

    public AskUserTool(String description) {
        definition = ToolDefinition.builder()
            .name(NAME)
            .description(description)
            .inputSchema("""
                    {"type":"object","properties":{"question":{"type":"string"},
                    "options":{"type":"array","items":{"type":"string"}},"confirmWorkflowStart":{"type":"boolean"}},"required":["question"]}
                    """)
            .build();
    }

    public static boolean confirmsWorkflowStart(AssistantMessage.ToolCall ask) {
        JsonNode confirm = JSON.readTree(ask.arguments()).path("confirmWorkflowStart");
        return confirm.isBoolean() && confirm.asBoolean();
    }

    /** 保存发问者的工作消息与完整批次，公开问题和内部检查点同时提交。 */
    public static Map<String, Object> pause(String node, String thread, int iteration, List<Message> messages,
            AssistantMessage.ToolCall ask, List<String> actions) {
        AssistantMessage assistant = (AssistantMessage) messages.get(messages.size() - 1);
        List<AssistantMessage.ToolCall> calls = assistant.getToolCalls();
        JsonNode args = JSON.readTree(ask.arguments());
        String question = args.path("question").asString("").trim();
        if (question.isEmpty()) throw new IllegalArgumentException("提问不能为空");
        List<String> options = new ArrayList<>();
        args.path("options").forEach(option -> options.add(option.asString()));
        actions.stream().filter(action -> !options.contains(action)).forEach(options::add);
        Map<String, Object> pending = Map.of("interruptionId", UUID.randomUUID().toString(), "toolCallId", ask.id(),
                "question", question, "options", options);
        Map<String, Object> interruption = new LinkedHashMap<>(pending);
        interruption.put("position", calls.indexOf(ask));
        interruption.put("toolName", ask.name());
        interruption.put("arguments", ask.arguments());
        interruption.put("allowedDecisions", List.of("RESPONDED"));
        Map<String, String> ref = Map.of("childThreadId", thread, "childCheckpointId", UUID.randomUUID().toString());
        Map<String, Object> child = new LinkedHashMap<>(ref);
        child.put("agentName", node);
        child.put("cursor", "settleToolBatch");
        child.put("iteration", iteration);
        child.put("batchProgress", 0);
        child.put("messages", List.copyOf(messages));
        child.put("interruption", interruption);
        return Map.of("childRef", ref, "child", child, "pendingQuestion", pending,
                "answer", assistant.getText().isBlank() ? question : assistant.getText() + "\n" + question);
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return definition;
    }

    @Override
    public String call(String arguments) {
        throw new IllegalStateException("ask_user 需要通过检查点接收用户回复");
    }
}
