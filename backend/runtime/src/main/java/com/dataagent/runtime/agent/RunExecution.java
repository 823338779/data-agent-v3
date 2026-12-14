package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventType;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.model.agent.AgentToolCall;
import com.dataagent.model.chat.PendingQuestion;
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
import lombok.experimental.Accessors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/**
 * 一次受理后的执行上下文。普通聊天和接管后的工作流在同一个 Run 内共享消息序号、模型轮次和事件流。
 * 用户回复待答问题时会受理新的 Run，并从已保存的聊天或工作流状态恢复。
 */
@Slf4j
@Accessors(fluent = true)
public final class RunExecution {
    /** 本次受理的账号身份，后续写入用它校验归属。 */
    @Getter private final AccountIdentity identity;
    /** 所属会话的稳定标识；同一会话的续答不会更换它。 */
    @Getter private final String sessionId;
    /** 本次受理的执行标识；续答会获得新的 Run ID。 */
    @Getter private final String runId;
    /** 受理时准备的本轮工具上下文，供模型和工具调用使用。 */
    @Getter private final Map<String, Object> toolContext;
    private final Consumer<AgentEvent> events;
    private final ConversationStore store;
    /** 本 Run 下一条待写入的公开消息序号；单条消息写入成功后才递增。 */
    @Getter private int nextSequence = 1;
    /** 本 Run 当前模型轮次；工作流接管或恢复时以调用方传入的轮次为准。 */
    @Getter private int modelIteration;
    private final StringBuffer partialText = new StringBuffer();
    /** 聊天上下文与待答断点；新会话在进入模型循环前初始化。 */
    @Getter private AgentState chatState;
    /** 当前绑定的工作流实例快照；普通聊天阶段没有绑定。 */
    @Getter private WorkflowSnapshot workflow;

    /** 由受理事务在登记 Run 并读取恢复状态后构造。这里只保存本轮上下文，不开启执行、不写库、不发事件。 */
    public RunExecution(AccountIdentity identity, String sessionId, String runId, Map<String, Object> toolContext,
            Consumer<AgentEvent> events, ConversationStore store, AgentState chatState, WorkflowSnapshot workflow) {
        this.identity = identity;
        this.sessionId = sessionId;
        this.runId = runId;
        this.toolContext = toolContext;
        this.events = events;
        this.store = store;
        this.chatState = chatState;
        this.workflow = workflow;
    }

    /** 没有可恢复的聊天快照时，由 ChatRuntime 在第一次调用模型前装入初始状态；只修改内存。 */
    void initializeChatState(AgentState chatState) {
        this.chatState = chatState;
    }

    /** 判断本 Run 是否已绑定工作流；不查询数据库，也不判断实例是否已结束。 */
    public boolean inWorkflow() {
        return workflow != null;
    }

    /** 工作流启动已提交或续答已受理后，设置当前快照和消息、模型游标。首次接管时保留独立的聊天状态副本。 */
    public void enterWorkflow(WorkflowSnapshot workflow, int nextSequence, int modelIteration) {
        // 新交接保留独立的公开聊天副本，续答已从库中读出独立状态。
        if (!inWorkflow()) chatState = ConversationTranscript.copyChatState(chatState);
        this.workflow = workflow;
        this.nextSequence = nextSequence;
        this.modelIteration = modelIteration;
    }

    /** 节点推进事务成功后，用存储层返回的新快照替换内存快照；这里不重复写库。 */
    public void advanceWorkflow(WorkflowSnapshot saved) {
        workflow = saved;
    }

    /** 受理事务提交、后台执行进入 ChatRuntime 后，发送 Run 开始事件。 */
    void started() {
        events.accept(AgentEvent.started(sessionId));
    }

    /** 普通聊天生成最终回答或进入待答时，一并提交可见回复、聊天快照和 Run 成功终态；存储成功后才发模型完成和 Run 完成事件。 */
    void finishCompleted(AssistantMessage visible) {
        store.finishCompleted(identity, runId, nextSequence, modelIteration, chatState, visible);
        modelCompleted(visible.getText());
        complete(visible.getText(), chatState.pendingQuestion());
    }

    /** 每次调用模型前递增本 Run 的模型轮次；仅普通聊天向前端发送模型开始事件。 */
    void startModel() {
        modelIteration++;
        if (!inWorkflow()) events.accept(AgentEvent.modelStarted(sessionId, modelIteration));
    }

    /** 收到模型正文增量时，普通聊天先缓存在内存，再推送给前端；工作流内部的正文不经此处公开，也不逐段写库。 */
    void textDelta(String text) {
        if (inWorkflow()) return;
        partialText.append(text);
        events.accept(AgentEvent.textDelta(sessionId, modelIteration, text));
    }

    /** 写入完整的公开助手消息；成功后清除流式文本缓存，返回本条序号并推进下一序号。不发事件。 */
    public int appendAssistant(AssistantMessage message) {
        store.appendAssistant(identity, runId, nextSequence, modelIteration, message);
        partialText.setLength(0);
        return nextSequence++;
    }

    /** 执行工具批次前先保存含工具调用的模型回复，返回序号供回执关联。普通聊天在落库后发模型完成事件。 */
    public int saveToolRequest(AssistantMessage message) {
        int sequence = appendAssistant(message);
        if (!inWorkflow()) modelCompleted(message.getText());
        return sequence;
    }

    /** 推送当前模型轮次的完整正文事件，不写库，也不结束 Run；公开时机由调用方决定。 */
    public void modelCompleted(String text) {
        events.accept(AgentEvent.modelCompleted(sessionId, modelIteration, text));
    }

    /** 提交单个公开工具回执并记录耗时；成功后推进消息序号。这里不发事件，由调用方在提交后通知前端。 */
    public void appendTool(ToolBatchOrigin origin, ToolResultPart receipt, long durationMs) {
        runUninterruptibly(() -> {
            store.appendToolResult(identity, runId, nextSequence, modelIteration,
                    origin.originAssistantMessageSequence(), located(receipt, origin), durationMs);
            nextSequence++;
            return null;
        });
    }

    /** 为跨 Run 的公开回执补上原 Run 标识，以便关联原助手消息；同 Run 回执和模型历史不改动。 */
    public ToolResultPart located(ToolResultPart receipt, ToolBatchOrigin origin) {
        if (runId.equals(origin.originRunId())) return receipt;
        Map<String, String> attributes = new LinkedHashMap<>(receipt.attributes());
        attributes.put(ConversationTranscript.TOOL_ORIGIN_RUN, origin.originRunId());
        return receipt.withAttributes(attributes);
    }

    /** 向前端告知工具已开始，或展示工作流已挂起的提问；只发事件，不写入回执。 */
    public void toolStarted(ToolCall call) {
        publishTool(AgentEventType.TOOL_STARTED, new AgentToolCall(call.id(), call.name(), call.arguments(), null, false, null));
    }

    /** 回执已经提交后，按回执标志发送工具完成或跳过事件；不重复写入回执。 */
    public void toolCommitted(ToolCall call, ToolResultPart receipt, Long durationMs) {
        AgentEventType type = receipt.attributes().containsKey(ConversationTranscript.TOOL_SKIPPED)
                ? AgentEventType.TOOL_SKIPPED : AgentEventType.TOOL_COMPLETED;
        publishTool(type, new AgentToolCall(call.id(), call.name(), call.arguments(),
                receipt.toToolResponse().responseData(), receipt.isError(), durationMs));
    }

    /** 使用当前会话和模型轮次推送工具进度；发送异常只记录告警，不改变工具结果或持久化状态。 */
    private void publishTool(AgentEventType type, AgentToolCall call) {
        try {
            events.accept(AgentEvent.tool(type, sessionId, modelIteration, call));
        } catch (RuntimeException failure) {
            log.warn("工具进度推送失败：{}", failure.getClass().getSimpleName());
        }
    }

    /** 收尾事务成功后通知前端本次 Run 已结束；带待答问题时，仍可在同一会话另开 Run 续答。这里不写库。 */
    public void complete(String text, PendingQuestion question) {
        events.accept(AgentEvent.completed(sessionId, modelIteration, text, AgentTerminalStatus.COMPLETED, question));
    }

    /** 超出模型轮次上限后发送对应的终态事件；调用方负责先写入未完成终态。 */
    public void iterationLimit() {
        events.accept(AgentEvent.completed(sessionId, modelIteration, null, AgentTerminalStatus.ITERATION_LIMIT, null));
    }

    /** 向前端发送本次运行的失败提示，不尝试写库；失败终态的持久化由调用方负责。 */
    public void error(String note) {
        events.accept(AgentEvent.error(sessionId, modelIteration, note));
    }

    /** 失败或超轮次时提交未完成终态，并在有缓存正文时一并保存。不写新的可恢复聊天快照，也不发事件。 */
    void finishIncomplete(ConversationRunStatus status, String note) {
        AssistantMessage partial = partialText.isEmpty() ? null : new AssistantMessage(partialText.toString());
        runUninterruptibly(() -> {
            store.finishIncomplete(identity, runId, status, note, nextSequence, modelIteration, partial);
            return null;
        });
    }

    /** 写入回执或失败终态时，临时清除进入方法时已有的线程中断标记，写入结束后恢复该标记。 */
    private static <T> T runUninterruptibly(Supplier<T> action) {
        boolean interrupted = Thread.interrupted();
        try {
            return action.get();
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
