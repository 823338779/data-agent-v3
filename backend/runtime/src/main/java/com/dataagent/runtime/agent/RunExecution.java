package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.RunContext;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.persistence.ConversationStore;
import java.util.Map;
import java.util.function.Consumer;
import lombok.Getter;
import lombok.experimental.Accessors;

/** 组合一次已受理 Run 的不可变上下文、实时进度游标、工作流轨道、事件发布和持久化写入。 */
@Getter
@Accessors(fluent = true)
public final class RunExecution {
    private final RunContext context;
    private final RunProgress progress;
    private final RunWorkflowTrack workflow;
    private final RunEventPublisher events;
    private final RunPersistence persistence;
    private final AgentLoopState initialChatState;

    /** 由受理事务传入恢复状态与依赖；这里只装配协作者，不启动执行。 */
    public RunExecution(AccountIdentity identity, String sessionId, String runId, Map<String, Object> toolContext,
            Consumer<AgentEvent> events, ConversationStore store, AgentLoopState initialChatState, WorkflowSnapshot claimedWorkflow) {
        this.context = new RunContext(identity, sessionId, runId, toolContext);
        this.progress = new RunProgress();
        this.workflow = new RunWorkflowTrack(claimedWorkflow);
        this.events = new RunEventPublisher(sessionId, this.progress, events);
        this.persistence = new RunPersistence(store, this.context, this.progress);
        this.initialChatState = initialChatState;
    }
}
