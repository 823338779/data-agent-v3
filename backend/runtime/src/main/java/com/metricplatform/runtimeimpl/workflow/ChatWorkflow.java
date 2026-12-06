package com.metricplatform.runtimeimpl.workflow;

import java.util.Map;
import java.time.Instant;
import java.util.List;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.AssistantMessage;

import java.util.UUID;
import org.springframework.ai.tool.ToolCallback;

/** 聊天入口持有 run，工作流只返回本轮可见答复及下次恢复的位置。 */
public interface ChatWorkflow {
    String CHAT_WAIT = "__chat_ask_user__";

    /** 普通聊天自身的人工问答、工具审批可独立于工作流恢复。 */
    static boolean isIndependentChatWait(Map<?, ?> checkpoint) {
        return CHAT_WAIT.equals(checkpoint.get("nextNode")) && !checkpoint.containsKey("startWorkflow")
                && !checkpoint.containsKey("requestedWorkflow");
    }

    record Reply(String text, Map<String, Object> checkpoint) {}

    interface NodeAgent { AssistantMessage call(List<Message> messages, List<ToolCallback> tools); }

    record StartRequest(String question, Instant askedAt, String confirmation, Instant confirmedAt) {}

    String description();
    Reply start(StartRequest request, UUID userId, List<Message> conversation, NodeAgent nodeAgent);
    Reply resume(StateGraph.Checkpoint checkpoint, UUID userId, List<Message> conversation,
            NodeAgent nodeAgent);
}
