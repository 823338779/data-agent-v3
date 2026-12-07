package com.dataagent.runtime.workflow;

import com.dataagent.tool.workflow.AskUserTool;
import com.dataagent.tool.workflow.UserInputRequired;
import com.dataagent.model.workflow.PendingQuestion;
import com.dataagent.model.workflow.WorkflowFeedback;
import com.dataagent.runtime.toolexecutor.AskUserResponse;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.tool.ToolCallback;

/** 暂停完整工具批次。恢复时按原顺序返回工具结果，再继续同一个模型会话。 */
public final class ChildAgent {
    public record Result(String arguments, Map<String, Object> waiting) {}
    private final ChatWorkflow.NodeAgent model;
    private final List<ToolCallback> tools;
    private final String completionTool;
    public ChildAgent(ChatWorkflow.NodeAgent model, List<ToolCallback> tools, String completionTool) {
        this.model = model;
        this.tools = List.copyOf(tools);
        this.completionTool = completionTool;
    }

    public Result run(String node, List<Message> initial, Map<String,Object> state, List<String> actions) {
        List<Message> messages = new ArrayList<>();
        String thread;
        int iteration;
        if (state.get("child") instanceof Map<?,?> child) {
            thread = (String) child.get("childThreadId");
            messages.addAll(resumeQuestion(node, state, calls -> {
                calls.forEach(call -> tool(call.name()));
                return execute(calls);
            }));
            iteration = ((Number) child.get("iteration")).intValue();
        } else {
            messages.addAll(initial);
            thread = UUID.randomUUID().toString();
            iteration = 0;
        }
        while (true) {
            iteration++;
            var assistant = model.call(List.copyOf(messages), tools);
            var calls = assistant.getToolCalls();
            var ids = new HashSet<String>();
            for (var call : calls) {
                if (call.id().isBlank() || !ids.add(call.id())) throw new IllegalStateException("工具调用标识重复或缺失");
                tool(call.name());
            }
            List<AssistantMessage.ToolCall> asks = calls.stream().filter(call -> call.name().equals(AskUserTool.NAME)).toList();
            if (calls.isEmpty() || asks.size() > 1 || calls.size() > 1 && calls.stream().anyMatch(c -> c.name().equals(completionTool))) {
                messages.add(new SystemMessage("请使用工具。每批最多合并为一个 ask_user，完成节点须单独调用。"));
                continue;
            }
            messages.add(assistant);
            if (!asks.isEmpty()) {
                ToolCall ask = asks.get(0);
                try {
                    tool(ask.name()).call(ask.arguments());
                    throw new IllegalStateException("提问工具未请求用户回答");
                } catch (UserInputRequired signal) {
                    LinkedHashSet<String> options = new LinkedHashSet<>(signal.options());
                    options.addAll(actions);
                    PendingQuestion pending = new PendingQuestion(UUID.randomUUID().toString(), ask.id(),
                            signal.question(), List.copyOf(options));
                    return new Result(ask.arguments(), waitForAnswer(node, thread, iteration, messages, pending));
                }
            }
            if (calls.get(0).name().equals(completionTool)) return new Result(calls.get(0).arguments(), Map.of());
            messages.add(ToolResponseMessage.builder().results(execute(calls)).build());
        }
    }

    private static Map<String, Object> waitForAnswer(String node, String thread, int iteration, List<Message> messages,
            PendingQuestion pending) {
        AssistantMessage batch = (AssistantMessage) messages.get(messages.size() - 1);
        ToolCall ask = batch.getToolCalls().stream().filter(call -> call.id().equals(pending.toolCallId())).findFirst().orElseThrow();
        Map<String, Object> question = Map.of("interruptionId", pending.interruptionId(), "toolCallId", ask.id(),
                "question", pending.question(), "options", pending.options());
        Map<String, String> ref = Map.of("childThreadId", thread, "childCheckpointId", UUID.randomUUID().toString());
        Map<String, Object> child = Map.of("childThreadId", thread, "childCheckpointId", ref.get("childCheckpointId"),
                "agentName", node, "cursor", "settleToolBatch", "iteration", iteration, "messages", List.copyOf(messages),
                "interruption", Map.of("interruptionId", pending.interruptionId(), "toolCallId", ask.id(),
                        "toolName", ask.name(), "arguments", ask.arguments(), "position", batch.getToolCalls().indexOf(ask)));
        String answer = batch.getText().isBlank() ? pending.question() : batch.getText() + "\n" + pending.question();
        return Map.of("childRef", ref, "child", child, "pendingQuestion", question, "answer", answer);
    }

    public static List<Message> verifyCheckpoint(Map<?, ?> state) {
        return questionHistory((String) state.get("nextNode"), state);
    }

    private static List<Message> questionHistory(String node, Map<?, ?> state) {
        Map<?, ?> child = (Map<?, ?>) state.get("child");
        Map<?, ?> ref = (Map<?, ?>) state.get("childRef");
        Map<?, ?> interruption = (Map<?, ?>) child.get("interruption");
        PendingQuestion pending = PendingQuestion.fromWorkflow(state);
        if (!node.equals(child.get("agentName")) || !"settleToolBatch".equals(child.get("cursor"))
                || !child.get("childThreadId").equals(ref.get("childThreadId"))
                || !child.get("childCheckpointId").equals(ref.get("childCheckpointId"))
                || !pending.interruptionId().equals(interruption.get("interruptionId"))
                || !pending.toolCallId().equals(interruption.get("toolCallId"))) throw invalidCheckpoint();
        List<Message> messages = ((List<?>) child.get("messages")).stream().map(Message.class::cast).toList();
        AssistantMessage batch = (AssistantMessage) messages.get(messages.size() - 1);
        pending.verifyAgainst(batch);
        ToolCall call = batch.getToolCalls().get(((Number) interruption.get("position")).intValue());
        if (!call.id().equals(pending.toolCallId()) || !call.name().equals(interruption.get("toolName"))
                || !call.arguments().equals(interruption.get("arguments"))) throw invalidCheckpoint();
        return messages;
    }

    private static IllegalStateException invalidCheckpoint() { return new IllegalStateException("反馈与原提问不匹配"); }

    private static List<Message> resumeQuestion(String node, Map<String, Object> state,
            Function<List<ToolCall>, List<ToolResultPart>> execute) {
        return AskUserResponse.resume(questionHistory(node, state), PendingQuestion.fromWorkflow(state),
                new WorkflowFeedback((String) state.get("interruptionId"), (String) state.get("toolCallId")),
                (String) state.get("userReply"), (String) state.get("receivedAt"), execute);
    }

    private ToolCallback tool(String name) {
        return tools.stream().filter(t -> t.getToolDefinition().name().equals(name)).findFirst().orElseThrow();
    }

    private List<ToolResultPart> execute(List<AssistantMessage.ToolCall> calls) {
        List<ToolResultPart> receipts = new ArrayList<>();
        for (AssistantMessage.ToolCall call : calls) {
            String result = call.name().equals(completionTool) ? call.arguments() : tool(call.name()).call(call.arguments());
            receipts.add(ToolResultPart.of(new ToolResponseMessage.ToolResponse(call.id(), call.name(), result)));
        }
        return receipts;
    }
}
