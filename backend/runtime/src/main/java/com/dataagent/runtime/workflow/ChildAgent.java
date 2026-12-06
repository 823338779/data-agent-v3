package com.dataagent.runtime.workflow;

import com.dataagent.tool.workflow.AskUserTool;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.ai.chat.messages.AssistantMessage;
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
    private final HumanInTheLoopHook humanReview;

    public ChildAgent(ChatWorkflow.NodeAgent model, List<ToolCallback> tools, String completionTool) {
        this(model, tools, completionTool, new HumanInTheLoopHook());
    }

    public ChildAgent(ChatWorkflow.NodeAgent model, List<ToolCallback> tools, String completionTool, HumanInTheLoopHook humanReview) {
        this.humanReview = humanReview;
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
            List<AssistantMessage.ToolCall> completion = new ArrayList<>();
            messages.addAll(humanReview.resume(node, state, tools, (calls, approved) -> {
                calls.stream().filter(call -> call.name().equals(completionTool)).forEach(completion::add);
                return execute(calls);
            }));
            if (!completion.isEmpty()) return new Result(completion.get(0).arguments(), Map.of());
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
            Map<String, Object> waiting = humanReview.interrupt(node, thread, iteration, messages, tools, actions);
            if (!waiting.isEmpty()) {
                String arguments = asks.isEmpty() ? "{}" : asks.get(0).arguments();
                return new Result(arguments, waiting);
            }
            if (calls.get(0).name().equals(completionTool)) return new Result(calls.get(0).arguments(), Map.of());
            messages.add(ToolResponseMessage.builder().results(execute(calls)).build());
        }
    }

    /** 受理回复前核对父游标、子版本、公开提问与原工具批次。 */
    public static void verifyCheckpoint(Map<?, ?> workflow) {
        HumanInTheLoopHook.verifyCheckpoint(workflow);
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
