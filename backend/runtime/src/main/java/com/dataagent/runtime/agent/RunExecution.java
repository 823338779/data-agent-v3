package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventType;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.model.agent.AgentToolCall;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.persistence.ConversationStore;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 一次已受理的 Run。聊天和后续工作流顺序执行，共用消息序号、模型轮次和事件流。 */
@Slf4j
@RequiredArgsConstructor
@Accessors(fluent = true)
public final class RunExecution {
    @Getter private final AccountIdentity identity;
    @Getter private final String sessionId;
    @Getter private final String runId;
    @Getter private final Map<String, Object> toolContext;
    private final Consumer<AgentEvent> events;
    private final ConversationStore store;
    @Getter private int nextSequence = 1;
    @Getter private int modelIteration;
    private final StringBuffer partialText = new StringBuffer();
    @Getter private AgentState chatState;
    @Getter private WorkflowSnapshot workflow;

    public void restore(AgentState chatState, WorkflowSnapshot workflow) {
        this.chatState = chatState;
        this.workflow = workflow;
    }

    public boolean inWorkflow() {
        return workflow != null;
    }

    public void enterWorkflow(WorkflowSnapshot workflow, int nextSequence, int modelIteration) {
        // 新交接保留独立的公开聊天副本，续答已从库中读出独立状态。
        if (!inWorkflow()) chatState = ConversationTranscript.copyChatState(chatState);
        this.workflow = workflow;
        this.nextSequence = nextSequence;
        this.modelIteration = modelIteration;
    }

    public void advanceWorkflow(WorkflowSnapshot saved) {
        workflow = saved;
    }

    void started() {
        events.accept(AgentEvent.started(sessionId));
    }

    void finishCompleted(AssistantMessage visible) {
        store.finishCompleted(identity, runId, nextSequence, modelIteration, chatState, visible);
        modelCompleted(visible.getText());
        complete(visible.getText(), chatState.pendingQuestion());
    }

    void startModel() {
        modelIteration++;
        if (!inWorkflow()) events.accept(AgentEvent.modelStarted(sessionId, modelIteration));
    }

    void textDelta(String text) {
        if (inWorkflow()) return;
        partialText.append(text);
        events.accept(AgentEvent.textDelta(sessionId, modelIteration, text));
    }

    public int appendAssistant(AssistantMessage message) {
        store.appendAssistant(identity, runId, nextSequence, modelIteration, message);
        partialText.setLength(0);
        return nextSequence++;
    }

    public int saveToolRequest(AssistantMessage message) {
        int sequence = appendAssistant(message);
        if (!inWorkflow()) modelCompleted(message.getText());
        return sequence;
    }

    public void modelCompleted(String text) {
        events.accept(AgentEvent.modelCompleted(sessionId, modelIteration, text));
    }

    public void appendTool(ToolBatchOrigin origin, ToolResultPart receipt, long durationMs) {
        runUninterruptibly(() -> {
            store.appendToolResult(identity, runId, nextSequence, modelIteration,
                    origin.originAssistantMessageSequence(), located(receipt, origin), durationMs);
            nextSequence++;
            return null;
        });
    }

    public ToolResultPart resolveMemory(PendingToolBatch pending, UserAnswer answer) {
        return runUninterruptibly(() -> {
            ToolResultPart result = store.resolveMemory(identity, runId, nextSequence, modelIteration, pending, answer);
            nextSequence++;
            return result;
        });
    }

    /** 只有跨 Run 的公开回执需要显式指回原助手消息，模型历史保留原始回执。 */
    public ToolResultPart located(ToolResultPart receipt, ToolBatchOrigin origin) {
        if (runId.equals(origin.originRunId())) return receipt;
        Map<String, String> attributes = new LinkedHashMap<>(receipt.attributes());
        attributes.put(ConversationTranscript.TOOL_ORIGIN_RUN, origin.originRunId());
        return receipt.withAttributes(attributes);
    }

    public void toolStarted(ToolCall call) {
        publishTool(AgentEventType.TOOL_STARTED, new AgentToolCall(call.id(), call.name(), call.arguments(), null, false, null));
    }

    public void toolCommitted(ToolCall call, ToolResultPart receipt, Long durationMs) {
        AgentEventType type = receipt.attributes().containsKey(ConversationTranscript.TOOL_SKIPPED)
                ? AgentEventType.TOOL_SKIPPED : AgentEventType.TOOL_COMPLETED;
        publishTool(type, new AgentToolCall(call.id(), call.name(), call.arguments(),
                receipt.toToolResponse().responseData(), receipt.isError(), durationMs));
    }

    private void publishTool(AgentEventType type, AgentToolCall call) {
        try {
            events.accept(AgentEvent.tool(type, sessionId, modelIteration, call));
        } catch (RuntimeException failure) {
            log.warn("工具进度推送失败：{}", failure.getClass().getSimpleName());
        }
    }

    public void complete(String text, PendingQuestion question) {
        events.accept(AgentEvent.completed(sessionId, modelIteration, text, AgentTerminalStatus.COMPLETED, question));
    }

    public void iterationLimit() {
        events.accept(AgentEvent.completed(sessionId, modelIteration, null, AgentTerminalStatus.ITERATION_LIMIT, null));
    }

    public void error(String note) {
        events.accept(AgentEvent.error(sessionId, modelIteration, note));
    }

    void finishIncomplete(ConversationRunStatus status, String note) {
        AssistantMessage partial = partialText.isEmpty() ? null : new AssistantMessage(partialText.toString());
        runUninterruptibly(() -> {
            store.finishIncomplete(identity, runId, status, note, nextSequence, modelIteration, partial);
            return null;
        });
    }

    /** 在线程已置中断标记时临时清除中断以完成关键落库，结束后恢复原中断状态。 */
    private static <T> T runUninterruptibly(Supplier<T> action) {
        boolean interrupted = Thread.interrupted();
        try {
            return action.get();
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
