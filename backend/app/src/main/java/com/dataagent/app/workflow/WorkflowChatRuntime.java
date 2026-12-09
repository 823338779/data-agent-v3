package com.dataagent.app.workflow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.dataagent.app.PostgresSaver;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.workflow.StartWorkflowTool;
import org.springframework.ai.tool.ToolCallback;
import java.util.Comparator;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventTypeEnum;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.model.workflow.WorkflowBinding;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.agent.ReactIterationLimitException;
import com.dataagent.runtime.agent.ToolScopeChangedException;
import com.dataagent.runtime.helper.AgentRunHelper;
import com.dataagent.runtime.workflow.AbstractWorkflowGraph;
import com.dataagent.runtime.workflow.NodeContext;
import com.dataagent.runtime.workflow.WorkflowDriver;
import com.dataagent.runtime.workflow.WorkflowGraph;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

/** 在聊天已受理的 Run 内启动或恢复业务图。 */
public final class WorkflowChatRuntime {
    private final PostgresSaver saver;
    private final Supplier<ReactAgent.Builder> agents;
    private final List<WorkflowGraph> graphs;
    private final WorkflowDriver driver;
    private final List<ToolCallback> chatTools;

    public WorkflowChatRuntime(PostgresSaver saver, List<AbstractWorkflowGraph> definitions, Supplier<ReactAgent.Builder> agents, List<ToolCallback> tools) {
        this.saver = saver;
        this.agents = agents;
        this.graphs = agents == null ? List.of() : definitions.stream().map(definition -> definition.build(agents)).toList();
        this.driver = new WorkflowDriver(graphs.toArray(WorkflowGraph[]::new));
        List<ToolCallback> callbacks = new ArrayList<>(tools.stream()
                .sorted(Comparator.comparing(tool -> tool.getToolDefinition().name())).toList());
        callbacks.add(new AskUserTool());
        if (!graphs.isEmpty()) {
            Map<String, String> descriptions = new LinkedHashMap<>();
            graphs.forEach(graph -> descriptions.put(graph.name(), graph.description()));
            callbacks.add(new StartWorkflowTool(descriptions));
        }
        this.chatTools = List.copyOf(callbacks);
    }

    public boolean configured() {
        return agents != null;
    }

    public Flux<AgentEvent> stream(AccountIdentity identity, String sessionId, String message,
            QuestionReply feedback, Map<String, Object> turn,
            Consumer<Runnable> afterAdmission) {
        RunStartContext start = saver.begin(identity, sessionId, new UserMessage(message), feedback);
        if (start.getWorkflow() == null) {
            Map<String, ReactAgent.RegisteredWorkflow> workflows = new LinkedHashMap<>();
            for (WorkflowGraph graph : graphs) {
                ReactAgent.WorkflowStarter starter = (confirmed, events, sequence, iteration, admittedState) -> {
                    String request = message + "\n已确认的对话上下文：" + confirmed;
                    WorkflowSnapshot initial = graph.start(Map.of("request", request));
                    WorkflowBinding binding = saver.startWorkflow(identity, sessionId, start.getRunId(), initial);
                    drive(identity, sessionId, turn, start.getRunId(), admittedState, binding,
                            events, sequence, iteration);
                };
                workflows.put(graph.name(), new ReactAgent.RegisteredWorkflow(graph.description(), starter));
            }
            return agents.get().tools(chatTools).build().streamAdmitted(identity, message, sessionId, turn, feedback, start, afterAdmission, workflows);
        }
        Sinks.Many<AgentEvent> sink = Sinks.many().unicast().onBackpressureBuffer();
        afterAdmission.accept(() -> Schedulers.boundedElastic().schedule(() -> {
            Consumer<AgentEvent> events = sink::tryEmitNext;
            try {
                AgentRunHelper.publish(events, AgentEventTypeEnum.STARTED, sessionId, 0, null, null, null);
                CheckpointState previous = start.getState();
                List<Message> history = new ArrayList<>(previous.system().messages());
                history.add(new UserMessage(message));
                CheckpointState resumed = new CheckpointState(new CheckpointState.SystemState(history, null), previous.businessData());
                drive(identity, sessionId, turn, start.getRunId(), resumed, start.getWorkflow(), events, 1, 1);
            } finally {
                sink.tryEmitComplete();
            }
        }));
        return sink.asFlux();
    }

    private void drive(AccountIdentity identity, String sessionId, Map<String, Object> turn,
            String runId, CheckpointState transcript, WorkflowBinding current,
            Consumer<AgentEvent> events, int sequence, int iteration) {
        try {
            Function<ReactAgent, NodeContext.ReactRunner> runners = agent -> agent.nodeRunner(identity, sessionId, runId, turn, events);
            while (true) {
                WorkflowSnapshot next = driver.step(current.snapshot(), turn, runners);
                if (next.pending() != null || WorkflowGraph.END.equals(next.node())) {
                    PendingQuestion question = next.pending() == null ? null : next.pending().question();
                    String text = question == null ? (String) next.data().get("result") : question.question();
                    AssistantMessage answer = new AssistantMessage(text);
                    List<Message> history = new ArrayList<>(transcript.system().messages());
                    history.add(answer);
                    CheckpointState visible = new CheckpointState(new CheckpointState.SystemState(history, null),
                            transcript.businessData());
                    saver.finishWorkflow(identity, runId, current, next, visible, sequence, iteration, answer);
                    AgentRunHelper.publish(events, AgentEventTypeEnum.MODEL_COMPLETED, sessionId, iteration, text, null, null);
                    events.accept(new AgentEvent(AgentEventTypeEnum.COMPLETED, sessionId, iteration, text, null,
                            AgentTerminalStatus.COMPLETED, question));
                    return;
                }
                current = saver.advanceWorkflow(identity, runId, current, next);
            }
        } catch (ToolScopeChangedException failure) {
            saver.rejectWorkflowResume(identity, runId, current, failure.getMessage());
            AgentRunHelper.publish(events, AgentEventTypeEnum.ERROR, sessionId, iteration,
                    failure.getMessage(), null, AgentTerminalStatus.FAILED);
        } catch (ReactIterationLimitException limit) {
            saver.finishIncomplete(identity, runId, ConversationRunStatus.ITERATION_LIMIT, limit.getMessage(),
                    sequence, limit.iterations(), null);
            AgentRunHelper.publish(events, AgentEventTypeEnum.COMPLETED, sessionId, limit.iterations(), null, null,
                    AgentTerminalStatus.ITERATION_LIMIT);
        } catch (RuntimeException failure) {
            AgentRunHelper.logFailure(failure);
            String note = "工作流执行中断，已保存的草稿可以继续核对。";
            saver.finishIncomplete(identity, runId, ConversationRunStatus.FAILED, note, sequence, iteration, null);
            AgentRunHelper.publish(events, AgentEventTypeEnum.ERROR, sessionId, iteration, note, null, AgentTerminalStatus.FAILED);
        }
    }
}
