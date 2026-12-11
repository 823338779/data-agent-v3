package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventType;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import lombok.Getter;
import lombok.experimental.Accessors;

/** 单次已受理 Run 的共享执行上下文，收敛身份、事件通道与持久化序号/轮次状态。 */
@Getter
@Accessors(fluent = true)
public final class RunExecution {
    private final AccountIdentity identity;
    private final String sessionId;
    private final String runId;
    private final Map<String, Object> toolContext;
    private final Consumer<AgentEvent> eventConsumer;
    private final boolean workflowNodeExecution;
    private final AtomicInteger nextMessageSequence;
    private final AtomicInteger runModelIteration;

    private RunExecution(AccountIdentity identity, String sessionId, String runId, Map<String, Object> toolContext,
            Consumer<AgentEvent> eventConsumer, boolean workflowNodeExecution,
            AtomicInteger nextMessageSequence, AtomicInteger runModelIteration) {
        this.identity = identity;
        this.sessionId = sessionId;
        this.runId = runId;
        this.toolContext = toolContext;
        this.eventConsumer = eventConsumer;
        this.workflowNodeExecution = workflowNodeExecution;
        this.nextMessageSequence = nextMessageSequence;
        this.runModelIteration = runModelIteration;
    }

    /** 创建顶层聊天 Run 的执行上下文。 */
    static RunExecution forChat(AccountIdentity identity, String sessionId, String runId,
            Map<String, Object> toolContext, Consumer<AgentEvent> eventConsumer) {
        return new RunExecution(identity, sessionId, runId, toolContext, eventConsumer, false,
                new AtomicInteger(1), new AtomicInteger(0));
    }

    /** 创建工作流节点内 ReAct 子循环的执行上下文：共享外层序号与轮次，只透出工具进度事件。 */
    public static RunExecution forWorkflowNode(AccountIdentity identity, String sessionId, String runId,
            Map<String, Object> toolContext, Consumer<AgentEvent> parentConsumer,
            AtomicInteger nextMessageSequence, AtomicInteger runModelIteration) {
        Consumer<AgentEvent> toolOnlyConsumer = event -> {
            if (event.getEventType() == AgentEventType.TOOL_STARTED
                    || event.getEventType() == AgentEventType.TOOL_COMPLETED
                    || event.getEventType() == AgentEventType.TOOL_SKIPPED) {
                event.setModelIteration(runModelIteration.get());
                parentConsumer.accept(event);
            }
        };
        return new RunExecution(identity, sessionId, runId, toolContext, toolOnlyConsumer, true,
                nextMessageSequence, runModelIteration);
    }

    void publish(AgentEvent event) {
        eventConsumer.accept(event);
    }

    int currentSequence() {
        return nextMessageSequence.get();
    }

    void advanceSequence() {
        nextMessageSequence.incrementAndGet();
    }

    void onModelIterationStarted() {
        if (workflowNodeExecution) {
            runModelIteration.incrementAndGet();
        }
    }

    int persistenceIteration(int localIteration) {
        return workflowNodeExecution ? runModelIteration.get() : localIteration;
    }

    /** 在线程已置中断标记时临时清除中断以完成关键落库，结束后恢复原中断状态。 */
    static void runUninterruptibly(Runnable action) {
        boolean interrupted = Thread.interrupted();
        try {
            action.run();
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
