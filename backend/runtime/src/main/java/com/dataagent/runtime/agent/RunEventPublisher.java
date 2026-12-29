package com.dataagent.runtime.agent;

import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventType;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.model.agent.AgentToolCall;
import com.dataagent.model.agent.ContextCompression;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.workflow.WorkflowNodeProgress;
import com.dataagent.model.workflow.WorkflowNodeStatus;
import com.dataagent.runtime.helper.ConversationTranscript;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 绑定当前会话与运行进度，构造并发送事件，不修改运行进度或存储。 */
@Slf4j
public final class RunEventPublisher {
    private final String sessionId;
    private final RunProgress progress;
    private final Consumer<AgentEvent> events;
    private WorkflowNodeProgress activeNode;

    /** 将本 Run 的事件发送到受理时提供的消费者。 */
    public RunEventPublisher(String sessionId, RunProgress progress, Consumer<AgentEvent> events) {
        this.sessionId = sessionId;
        this.progress = progress;
        this.events = events;
    }

    /** 受理事务提交、后台执行进入 ChatRuntime 后，发送 Run 开始事件。 */
    void started() {
        events.accept(AgentEvent.started(sessionId));
    }

    /** 普通聊天开始一次模型调用时发布事件，是否公开由调用方决定。 */
    void modelStarted() {
        events.accept(AgentEvent.modelStarted(sessionId, progress.modelCallCount()));
    }

    /** 发布已经被调用方确定为公开思考过程的流式增量。 */
    void reasoningDelta(String text) {
        events.accept(AgentEvent.reasoningDelta(sessionId, progress.modelCallCount(), text));
    }

    /** 发布已经被调用方确定为公开内容的流式增量。 */
    void textDelta(String text) {
        events.accept(AgentEvent.textDelta(sessionId, progress.modelCallCount(), text));
    }

    /** 推送当前模型轮次的完整正文事件，不写库，也不结束 Run；公开时机由调用方决定。 */
    public void modelCompleted(String text) {
        events.accept(AgentEvent.modelCompleted(sessionId, progress.modelCallCount(), text));
    }

    void contextCompression(int iteration, ContextCompression compression) {
        publishProgress(AgentEvent.contextCompression(sessionId, iteration, compression));
    }

    /** 节点状态与对应快照一起提交，工具从最近一次开始事件取得所属访问。 */
    public void workflowNode(WorkflowNodeProgress node) {
        activeNode = node.status() == WorkflowNodeStatus.RUNNING ? node : null;
        publishProgress(AgentEvent.workflowNode(sessionId, progress.modelCallCount(), node));
    }

    void endActiveNode(WorkflowNodeStatus status, String note) {
        if (activeNode != null) {
            workflowNode(activeNode.withStatus(status, note));
        }
    }

    /** 向前端告知工具已开始，或展示工作流已挂起的提问；只发事件，不写入回执。 */
    public void toolStarted(int callModelIteration, ToolCall call) {
        publishTool(callModelIteration, AgentEventType.TOOL_STARTED, new AgentToolCall(call.id(), call.name(), call.arguments(), null, false, null));
    }

    /** 回执已经提交后，按回执标志发送工具完成或跳过事件；不重复写入回执。 */
    public void toolCommitted(int callModelIteration, ToolCall call, ToolResultPart receipt, Long durationMs) {
        AgentEventType type = receipt.attributes().containsKey(ConversationTranscript.TOOL_SKIPPED)
                ? AgentEventType.TOOL_SKIPPED : AgentEventType.TOOL_COMPLETED;
        publishTool(callModelIteration, type, new AgentToolCall(call.id(), call.name(), call.arguments(),
                receipt.toToolResponse().responseData(), receipt.isError(), durationMs));
    }

    /** 使用当前会话和发起调用的模型轮次推送工具进度；发送异常只记录告警，不改变工具结果或持久化状态。 */
    private void publishTool(int callModelIteration, AgentEventType type, AgentToolCall call) {
        if (activeNode != null) call.setVisitId(activeNode.visitId());
        publishProgress(AgentEvent.tool(type, sessionId, callModelIteration, call));
    }

    private void publishProgress(AgentEvent event) {
        try {
            events.accept(event);
        } catch (RuntimeException failure) {
            log.warn("执行进度推送失败：{}", failure.getClass().getSimpleName());
        }
    }

    /** 收尾事务成功后通知前端本次 Run 已结束；带待答问题时，仍可在同一会话另开 Run 续答。这里不写库。 */
    public void complete(String text, PendingQuestion question, String pendingToolCallId) {
        events.accept(AgentEvent.completed(sessionId, progress.modelCallCount(), text, AgentTerminalStatus.COMPLETED,
                question, pendingToolCallId));
    }

    /** 超出模型轮次上限后发送对应的终态事件；调用方负责先写入未完成终态。 */
    public void iterationLimit() {
        events.accept(AgentEvent.completed(sessionId, progress.modelCallCount(), null, AgentTerminalStatus.ITERATION_LIMIT, null));
    }

    /** 向前端发送本次运行的失败提示，不尝试写库；失败终态的持久化由调用方负责。 */
    public void error(String note) {
        events.accept(AgentEvent.error(sessionId, progress.modelCallCount(), note));
    }
}
