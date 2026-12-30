package com.dataagent.runtime.workflow;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ReactRunScope;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.workflow.PausedAgentNode;
import com.dataagent.model.workflow.WorkflowNodeProgress;
import com.dataagent.model.workflow.WorkflowNodeStatus;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.helper.ConversationTranscript;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;

/** 每次只推进一个结构化节点，暂停直接返回等待快照，不依赖异常重入。 */
@RequiredArgsConstructor
@Accessors(fluent = true)
public final class WorkflowGraph {
    public static final String START = "__START__";
    public static final String END = "__END__";

    @Getter private final String workflowName;
    @Getter private final int definitionVersion;
    private final Map<String, WorkflowNode> nodes = new HashMap<>();
    private final Map<String, String> publicOutputs = new HashMap<>();
    private final Map<String, Function<WorkflowNodeContext, String>> edges = new HashMap<>();

    public void addActionNode(String id, Consumer<WorkflowNodeContext> action) {
        nodes.put(id, new WorkflowActionNode(action));
    }

    public void addHumanNode(String id, Function<WorkflowNodeContext, PendingQuestion> questionFactory,
            BiConsumer<WorkflowNodeContext, UserAnswer> answerHandler) {
        nodes.put(id, new WorkflowHumanNode(questionFactory, answerHandler));
    }

    public void addAgentNode(String id, ReactAgent agent, String instructionTemplate, String outputKey) {
        addAgentNode(id, agent, instructionTemplate, outputKey, null);
    }

    public void addAgentNode(String id, ReactAgent agent, String instructionTemplate, String outputKey,
            Consumer<WorkflowNodeContext> afterComplete) {
        nodes.put(id, new WorkflowAgentNode(agent, instructionTemplate, outputKey, afterComplete));
    }

    public void addEdge(String from, String to) {
        edges.put(from, context -> to);
    }

    /** 仅公开流程定义明确选择的业务结果，其他共享变量和 Agent 上下文保留在快照中。 */
    public void showNodeOutput(String nodeId, String key) {
        publicOutputs.put(nodeId, key);
    }

    WorkflowNodeProgress completedNode(WorkflowSnapshot current, WorkflowSnapshot next, UserAnswer consumedAnswer, boolean stopped) {
        if (stopped) return current.progress(WorkflowNodeStatus.STOPPED, (String) next.variables().get("result"));
        String key = publicOutputs.get(current.nodeId());
        String output = key == null ? null : (String) next.variables().get(key);
        if (current.humanQuestion() != null && consumedAnswer != null) {
            output = consumedAnswer.answerText();
        }
        return current.progress(WorkflowNodeStatus.COMPLETED, output);
    }

    public void addConditionEdge(String from, Function<WorkflowNodeContext, String> next) {
        edges.put(from, next);
    }

    WorkflowSnapshot start(Map<String, Object> data) {
        return WorkflowSnapshot.start(workflowName, definitionVersion, next(START, null), data);
    }

    /**
     * 按节点类型推进快照当前所在的节点：
     * - 节点暂停：直接返回停留在当前节点的等待快照；
     * - 节点完成：按出边计算下一节点并返回新的访问快照。
     */
    WorkflowSnapshot step(WorkflowSnapshot snapshot, UserAnswer answer, RunExecution runExecution) {
        Map<String, Object> toolContext = runExecution == null ? Map.of() : runExecution.context().toolContext();
        WorkflowNodeContext context = new WorkflowNodeContext(snapshot, toolContext, runExecution);
        WorkflowNode node = nodes.get(snapshot.nodeId());
        if (node instanceof WorkflowActionNode actionNode) {
            actionNode.action().accept(context);
            return snapshot.nextNode(next(snapshot.nodeId(), context), context.variables());
        }
        if (node instanceof WorkflowHumanNode humanNode) {
            return stepHuman(humanNode, snapshot, answer, context);
        }
        if (node instanceof WorkflowAgentNode agentNode) {
            return stepAgent(agentNode, snapshot, answer, context, runExecution);
        }
        throw new IllegalStateException("未注册的工作流节点：" + snapshot.nodeId());
    }

    private WorkflowSnapshot stepHuman(WorkflowHumanNode node, WorkflowSnapshot snapshot, UserAnswer answer,
            WorkflowNodeContext context) {
        PendingQuestion existing = snapshot.humanQuestion();
        if (existing == null) {
            PendingQuestion question = node.questionFactory().apply(context);
            return snapshot.withHumanQuestion(question, context.variables());
        }
        if (answer == null) {
            throw new IllegalStateException("人工节点缺少待消费的用户答复");
        }
        if (!existing.accepts(answer.questionReply(), answer.answerText())) {
            throw new IllegalStateException("答复与待答问题不匹配");
        }
        node.answerHandler().accept(context, answer);
        return snapshot.nextNode(next(snapshot.nodeId(), context), context.variables());
    }

    private WorkflowSnapshot stepAgent(WorkflowAgentNode node, WorkflowSnapshot snapshot, UserAnswer answer,
            WorkflowNodeContext context, RunExecution runExecution) {
        ReactAgent agent = node.agent();
        PausedAgentNode paused = snapshot.pausedAgent();
        ReactRunScope nodeScope = ReactRunScope.workflowNode(snapshot);
        AgentLoopState state;
        if (paused == null) {
            String instruction = context.renderInstruction(node.instructionTemplate());
            state = new AgentLoopState(List.of(new SystemMessage(agent.systemPrompt()), new UserMessage(instruction)));
            agent.run(runExecution, state, null, nodeScope);
        } else {
            if (!paused.agentName().equals(agent.agentName())) {
                throw new IllegalStateException("活动 ReAct 与当前节点不匹配");
            }
            if (answer == null) {
                throw new IllegalStateException("子 Agent 节点缺少待消费的用户答复");
            }
            state = ConversationTranscript.copyState(paused.agentState());
            agent.run(runExecution, state, answer, nodeScope);
        }

        if (state.getPendingToolBatch() != null) {
            return snapshot.withPausedAgent(agent.agentName(), state, context.variables());
        }
        if (state.getStopCode() != null) {
            context.markStopped(state.getStopCode());
        } else {
            context.variables().put(node.outputKey(), state.lastAssistant().getText());
            if (node.afterComplete() != null) {
                node.afterComplete().accept(context);
            }
        }
        return snapshot.nextNode(next(snapshot.nodeId(), context), context.variables());
    }

    private String next(String id, WorkflowNodeContext context) {
        String next = edges.get(id).apply(context);
        if (!END.equals(next) && !nodes.containsKey(next)) {
            throw new IllegalStateException("节点没有可用的出边：" + id);
        }
        return next;
    }
}
