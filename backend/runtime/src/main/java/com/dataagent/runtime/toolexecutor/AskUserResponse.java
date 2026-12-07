package com.dataagent.runtime.toolexecutor;

import com.dataagent.model.workflow.PendingQuestion;
import com.dataagent.tool.workflow.AskUserTool;
import com.dataagent.model.workflow.WorkflowFeedback;
import com.dataagent.runtime.workflow.StaleWorkflowFeedbackException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

public final class AskUserResponse {
    private AskUserResponse() {}

    /** 用户回答完成原提问调用，同批其他工具执行后按模型请求的顺序返回。 */
    public static List<Message> resume(List<Message> history, PendingQuestion pending, WorkflowFeedback feedback,
            String answer, String receivedAt, Function<List<ToolCall>, List<ToolResultPart>> execute) {
        if (!pending.matches(feedback)) throw new StaleWorkflowFeedbackException();
        if (answer == null || answer.isBlank()) throw new IllegalArgumentException("用户回答不能为空");
        AssistantMessage batch = (AssistantMessage) history.get(history.size() - 1);
        pending.verifyAgainst(batch);
        List<ToolCall> calls = batch.getToolCalls();
        List<ToolCall> remaining = calls.stream().filter(call -> !call.id().equals(pending.toolCallId())).toList();
        Map<String, ToolResultPart> results = new HashMap<>();
        results.put(pending.toolCallId(), ToolResultPart.of(new ToolResponseMessage.ToolResponse(
                pending.toolCallId(), AskUserTool.NAME, answer)));
        if (!remaining.isEmpty()) execute.apply(remaining).forEach(result -> results.put(result.id(), result));
        ToolResponseMessage.Builder response = ToolResponseMessage.builder()
                .results(calls.stream().map(call -> results.get(call.id())).toList());
        if (receivedAt != null) response.metadata(Map.of("receivedAt", receivedAt));
        List<Message> messages = new ArrayList<>(history);
        messages.add(response.build());
        return messages;
    }
}
