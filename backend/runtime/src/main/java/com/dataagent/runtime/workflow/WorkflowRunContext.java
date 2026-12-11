package com.dataagent.runtime.workflow;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** 单次工作流运行期间在驱动器、节点上下文与 ReAct 节点执行器之间传递的共享执行上下文。 */
public record WorkflowRunContext(
        AccountIdentity identity,
        String sessionId,
        String runId,
        Map<String, Object> toolContext,
        Consumer<AgentEvent> eventConsumer,
        AtomicInteger nextMessageSequence,
        AtomicInteger runModelIteration) {}
