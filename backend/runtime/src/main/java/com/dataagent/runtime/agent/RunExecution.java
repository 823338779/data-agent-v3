package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.persistence.ConversationStore;
import java.util.Map;
import java.util.function.Consumer;
import lombok.Getter;
import lombok.experimental.Accessors;

/** 组合一次已受理 Run 的内存状态、事件发布和持久化写入。 */
@Getter
@Accessors(fluent = true)
public final class RunExecution {
    private final RunState state;
    private final RunEventPublisher events;
    private final RunPersistence persistence;

    /** 由受理事务传入恢复状态与依赖；这里只装配协作者，不启动执行。 */
    public RunExecution(AccountIdentity identity, String sessionId, String runId, Map<String, Object> toolContext,
            Consumer<AgentEvent> events, ConversationStore store, AgentState chatState, WorkflowSnapshot workflow) {
        this.state = new RunState(identity, sessionId, runId, toolContext, chatState, workflow);
        this.events = new RunEventPublisher(sessionId, events);
        this.persistence = new RunPersistence(store);
    }
}
