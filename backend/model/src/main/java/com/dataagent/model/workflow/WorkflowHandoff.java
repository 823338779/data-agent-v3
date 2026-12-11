package com.dataagent.model.workflow;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.persistence.CheckpointState;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 顶层聊天交接给工作流时传递的完整上下文。 */
public record WorkflowHandoff(AccountIdentity identity, String sessionId, String runId, String userMessage,
        Map<String, Object> toolContextValues, Consumer<AgentEvent> eventConsumer, String workflowName,
        String confirmedRequest, int nextSequence, int modelIteration, CheckpointState admittedState,
        int assistantMessageSequence, List<ToolResultPart> receipts) {}
