package com.dataagent.runtime.agent;

import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.RunContext;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.persistence.ConversationStore;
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

    /** 装配单次 Run 的运行期协作者，不持有可恢复对话状态，也不启动执行。 */
    public RunExecution(RunContext context, WorkflowSnapshot claimedWorkflow,
            Consumer<AgentEvent> events, ConversationStore store) {
        this.context = context;
        this.progress = new RunProgress();
        this.workflow = new RunWorkflowTrack(claimedWorkflow);
        this.events = new RunEventPublisher(context.sessionId(), this.progress, events);
        this.persistence = new RunPersistence(store, this.context, this.progress);
    }
}
