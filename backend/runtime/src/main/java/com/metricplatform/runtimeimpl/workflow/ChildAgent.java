package com.metricplatform.runtimeimpl.workflow;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.tool.ToolCallback;
import tools.jackson.databind.json.JsonMapper;

/** 暂停完整工具批次。恢复时按原顺序返回工具结果，再继续同一个模型会话。 */
public final class ChildAgent {
    private static final JsonMapper JSON = JsonMapper.builder().build();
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
            Map<?,?> interruption = (Map<?,?>) child.get("interruption");
            thread = (String) child.get("childThreadId");
            if (!interruption.get("interruptionId").equals(state.get("interruptionId"))
                    || !interruption.get("toolCallId").equals(state.get("toolCallId")))
                throw new IllegalStateException("反馈与当前子检查点不匹配");
            ((List<?>) child.get("messages")).forEach(message -> messages.add((Message) message));
            settle(messages, pendingBatch(state, node), (String) state.get("userReply"), (String) state.get("receivedAt"));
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
            var asks = calls.stream().filter(call -> call.name().equals("ask_user")).toList();
            if (calls.isEmpty() || asks.size() > 1 || calls.size() > 1 && calls.stream().anyMatch(c -> c.name().equals(completionTool))) {
                messages.add(new SystemMessage("请使用工具。每批最多合并为一个 ask_user，完成节点须单独调用。"));
                continue;
            }
            messages.add(assistant);
            if (!asks.isEmpty()) {
                var ask = asks.get(0);
                var args = JSON.readTree(ask.arguments());
                String question = args.path("question").asString("").trim();
                if (question.isEmpty()) throw new IllegalArgumentException("提问不能为空");
                var options = new ArrayList<String>();
                args.path("options").forEach(option -> options.add(option.asString()));
                actions.stream().filter(action -> !options.contains(action)).forEach(options::add);
                var pending = Map.<String,Object>of("interruptionId", UUID.randomUUID().toString(), "toolCallId", ask.id(),
                        "question", question, "options", options);
                var interruption = new LinkedHashMap<>(pending);
                interruption.put("position", calls.indexOf(ask));
                interruption.put("toolName", ask.name());
                interruption.put("arguments", ask.arguments());
                interruption.put("allowedDecisions", List.of("RESPONDED"));
                var ref = Map.of("childThreadId", thread, "childCheckpointId", UUID.randomUUID().toString());
                var child = new LinkedHashMap<String,Object>(ref);
                child.put("agentName", node);
                child.put("cursor", "settleToolBatch");
                child.put("iteration", iteration);
                child.put("batchProgress", 0);
                child.put("messages", List.copyOf(messages));
                child.put("interruption", interruption);
                return new Result(ask.arguments(), Map.of("childRef",ref,"child",child,"pendingQuestion",pending,
                        "answer",assistant.getText().isBlank() ? question : assistant.getText()+"\n"+question));
            }
            if (calls.get(0).name().equals(completionTool)) return new Result(calls.get(0).arguments(), Map.of());
            settle(messages, calls, null, null);
        }
    }

    /** 受理回复前核对父游标、子版本、公开提问与原工具批次。 */
    public static void verifyCheckpoint(Map<?, ?> workflow) {
        pendingBatch(workflow, (String) workflow.get("nextNode"));
    }

    private static List<AssistantMessage.ToolCall> pendingBatch(Map<?, ?> state, String node) {
        var child = (Map<?, ?>) state.get("child");
        var ref = (Map<?, ?>) state.get("childRef");
        var interruption = (Map<?, ?>) child.get("interruption");
        var pending = PendingQuestion.fromWorkflow(state);
        if (!node.equals(child.get("agentName")) || !"settleToolBatch".equals(child.get("cursor"))
                || !child.get("childThreadId").equals(ref.get("childThreadId"))
                || !child.get("childCheckpointId").equals(ref.get("childCheckpointId"))
                || !pending.interruptionId().equals(interruption.get("interruptionId"))
                || !pending.toolCallId().equals(interruption.get("toolCallId"))
                || !List.of("RESPONDED").equals(interruption.get("allowedDecisions"))) {
            throw new IllegalStateException("反馈与当前子检查点不匹配");
        }
        var messages = (List<?>) child.get("messages");
        var batch = ((AssistantMessage) messages.get(messages.size() - 1)).getToolCalls();
        var ask = batch.get(((Number) interruption.get("position")).intValue());
        if (!ask.name().equals("ask_user") || !ask.name().equals(interruption.get("toolName"))
                || !ask.id().equals(pending.toolCallId()) || !ask.arguments().equals(interruption.get("arguments"))) {
            throw new IllegalStateException("待答调用与工具批次不匹配");
        }
        return batch;
    }

    private ToolCallback tool(String name) {
        return tools.stream().filter(t -> t.getToolDefinition().name().equals(name)).findFirst().orElseThrow();
    }

    private void settle(List<Message> messages, List<AssistantMessage.ToolCall> calls, String answer, String receivedAt) {
        var receipts = new ArrayList<ToolResultPart>();
        for (var call : calls) {
            String result = call.name().equals("ask_user") ? answer : tool(call.name()).call(call.arguments());
            receipts.add(ToolResultPart.of(new ToolResponseMessage.ToolResponse(call.id(), call.name(), result)));
        }
        var response = ToolResponseMessage.builder().results(receipts);
        if (receivedAt != null) response.metadata(Map.of("receivedAt", receivedAt));
        messages.add(response.build());
    }
}
