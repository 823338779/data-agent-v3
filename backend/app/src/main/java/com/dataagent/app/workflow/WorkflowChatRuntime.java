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
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.model.agent.AgentToolCall;
import org.springframework.ai.chat.messages.part.ToolResultPart;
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
        // 未领取到工作流实例时由普通聊天开始，已领取的实例直接由驱动器恢复。
        if (start.getWorkflow() == null) {
            Map<String, ReactAgent.WorkflowStarter> workflows = new LinkedHashMap<>();
            for (WorkflowGraph graph : graphs) {
                ReactAgent.WorkflowStarter starter = (confirmed, events, sequence, iteration, admittedState, assistantSequence, receipts) -> {
                    String request = message + "\n已确认的对话上下文：" + confirmed;
                    // 工作流只收到约定的请求数据，原聊天快照另用于后续对话连续性。
                    WorkflowSnapshot initial = graph.start(Map.of("request", request));
                    // 同一事务绑定当前 Run 并写入启动和未执行回执；成功后再发事件。
                    WorkflowBinding binding = saver.startWorkflow(identity, sessionId, start.getRunId(), initial,
                            sequence, iteration, assistantSequence, receipts);
                    List<Message> messages = admittedState.system().messages();
                    AssistantMessage batch = (AssistantMessage) messages.get(messages.size() - 2);
                    for (ToolResultPart receipt : receipts) {
                        AssistantMessage.ToolCall call = batch.getToolCalls().stream()
                                .filter(candidate -> candidate.id().equals(receipt.id())).findFirst().orElseThrow();
                        AgentEventTypeEnum event = receipt.attributes().containsKey(ConversationTranscript.TOOL_SKIPPED)
                                ? AgentEventTypeEnum.TOOL_SKIPPED : AgentEventTypeEnum.TOOL_COMPLETED;
                        AgentRunHelper.publish(events, event, sessionId, iteration, null,
                                new AgentToolCall(call.id(), call.name(), call.arguments(),
                                        receipt.toToolResponse().responseData(), false, null), null);
                    }
                    drive(identity, sessionId, turn, start.getRunId(), admittedState, binding,
                            events, sequence + receipts.size(), iteration);
                };
                workflows.put(graph.name(), starter);
            }
            return agents.get().tools(chatTools).build().streamAdmitted(identity, message, sessionId, turn, feedback, start, afterAdmission, workflows);
        }
        // 工作流回复已由 Saver 领取，等受理事务提交再调度节点。
        Sinks.Many<AgentEvent> sink = Sinks.many().unicast().onBackpressureBuffer();
        afterAdmission.accept(() -> Schedulers.boundedElastic().schedule(() -> {
            Consumer<AgentEvent> events = sink::tryEmitNext;
            try {
                AgentRunHelper.publish(events, AgentEventTypeEnum.STARTED, sessionId, 0, null, null, null);
                // 这里拼接的是公开聊天记录，节点恢复仍从已领取实例的快照取数据。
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
                // 一次推进只执行当前快照指向的节点或恢复它，不从图的起点重放。
                WorkflowSnapshot next = driver.step(current.snapshot(), turn, runners);
                if (next.pending() != null || WorkflowGraph.END.equals(next.node())) {
                    PendingQuestion question = next.pending();
                    String text = question == null ? (String) next.data().get("result") : question.question();
                    AssistantMessage answer = new AssistantMessage(text);
                    List<Message> history = new ArrayList<>(transcript.system().messages());
                    history.add(answer);
                    CheckpointState visible = new CheckpointState(new CheckpointState.SystemState(history, null),
                            transcript.businessData());
                    // 一次提交公开回复、聊天快照和工作流等待/结束状态，再通知前端。
                    saver.finishWorkflow(identity, runId, current, next, visible, sequence, iteration, answer);
                    AgentRunHelper.publish(events, AgentEventTypeEnum.MODEL_COMPLETED, sessionId, iteration, text, null, null);
                    events.accept(new AgentEvent(AgentEventTypeEnum.COMPLETED, sessionId, iteration, text, null,
                            AgentTerminalStatus.COMPLETED, question));
                    return;
                }
                // 先保存下一节点的快照和版本，再开始下一次推进。
                current = saver.advanceWorkflow(identity, runId, current, next);
            }
        } catch (ToolScopeChangedException failure) {
            // 恢复工具范围不满足时归还待答，不能用新配置贸然执行剩余工具。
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
