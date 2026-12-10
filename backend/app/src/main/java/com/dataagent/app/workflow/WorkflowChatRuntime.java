package com.dataagent.app.workflow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicInteger;

import com.dataagent.app.PostgresConversationStore;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.workflow.StartWorkflowTool;
import org.springframework.ai.tool.ToolCallback;
import java.util.Comparator;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventType;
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
import com.dataagent.runtime.helper.AgentRunSupport;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.model.agent.AgentToolCall;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import com.dataagent.runtime.workflow.AbstractWorkflowDefinition;
import com.dataagent.runtime.workflow.WorkflowNodeContext;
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
    private final PostgresConversationStore conversationStore;
    private final Supplier<ReactAgent.Builder> agentBuilderFactory;
    private final List<WorkflowGraph> graphs;
    private final WorkflowDriver driver;
    private final List<ToolCallback> chatTools;

    public WorkflowChatRuntime(PostgresConversationStore conversationStore, List<AbstractWorkflowDefinition> definitions, Supplier<ReactAgent.Builder> agentBuilderFactory, List<ToolCallback> tools) {
        this.conversationStore = conversationStore;
        this.agentBuilderFactory = agentBuilderFactory;
        this.graphs = agentBuilderFactory == null ? List.of() : definitions.stream().map(definition -> definition.build(agentBuilderFactory)).toList();
        this.driver = new WorkflowDriver(graphs.toArray(WorkflowGraph[]::new));
        List<ToolCallback> callbacks = new ArrayList<>(tools.stream()
                .sorted(Comparator.comparing(tool -> tool.getToolDefinition().name())).toList());
        callbacks.add(new AskUserTool());
        if (!graphs.isEmpty()) {
            Map<String, String> descriptions = new LinkedHashMap<>();
            graphs.forEach(graph -> descriptions.put(graph.workflowName(), graph.description()));
            callbacks.add(new StartWorkflowTool(descriptions));
        }
        this.chatTools = List.copyOf(callbacks);
    }

    public boolean configured() {
        return agentBuilderFactory != null;
    }

    public Flux<AgentEvent> stream(AccountIdentity identity, String sessionId, String message,
            QuestionReply questionReply, Map<String, Object> toolContextValues,
            Consumer<Runnable> afterAdmission) {
        RunStartContext start = conversationStore.begin(identity, sessionId, new UserMessage(message), questionReply);
        // 未领取到工作流实例时由普通聊天开始，已领取的实例直接由驱动器恢复。
        if (start.getWorkflowBinding() == null) {
            Map<String, ReactAgent.WorkflowStarter> workflows = new LinkedHashMap<>();
            for (WorkflowGraph graph : graphs) {
                ReactAgent.WorkflowStarter starter = (confirmed, eventConsumer, messageSequence, initialModelIteration, admittedState, assistantMessageSequence, receipts) -> {
                    String request = message + "\n已确认的对话上下文：" + confirmed;
                    // 工作流只收到约定的请求数据，原聊天快照另用于后续对话连续性。
                    WorkflowSnapshot initial = graph.start(Map.of("request", request));
                    // 同一事务绑定当前 Run 并写入启动和未执行回执；成功后再发事件。
                    WorkflowBinding binding = conversationStore.startWorkflow(identity, sessionId, start.getRunId(), initial,
                            messageSequence, initialModelIteration, assistantMessageSequence, receipts);
                    List<Message> messages = admittedState.executionState().messages();
                    AssistantMessage batch = (AssistantMessage) messages.get(messages.size() - 2);
                    for (ToolResultPart receipt : receipts) {
                        AssistantMessage.ToolCall call = batch.getToolCalls().stream()
                                .filter(candidate -> candidate.id().equals(receipt.id())).findFirst().orElseThrow();
                        AgentEventType event = receipt.attributes().containsKey(ConversationTranscript.TOOL_SKIPPED)
                                ? AgentEventType.TOOL_SKIPPED : AgentEventType.TOOL_COMPLETED;
                        AgentRunSupport.publish(eventConsumer, event, sessionId, initialModelIteration, null,
                                new AgentToolCall(call.id(), call.name(), call.arguments(),
                                        receipt.toToolResponse().responseData(), false, null), null);
                    }
                    drive(identity, sessionId, toolContextValues, start.getRunId(), admittedState, binding,
                            eventConsumer, messageSequence + receipts.size(), initialModelIteration);
                };
                workflows.put(graph.workflowName(), starter);
            }
            return agentBuilderFactory.get().tools(chatTools).build().streamAdmitted(identity, message, sessionId, toolContextValues, questionReply, start, afterAdmission, workflows);
        }
        // 工作流回复已由 ConversationStore 领取，等受理事务提交再调度节点。
        Sinks.Many<AgentEvent> eventSink = Sinks.many().unicast().onBackpressureBuffer();
        afterAdmission.accept(() -> Schedulers.boundedElastic().schedule(() -> {
            Consumer<AgentEvent> eventConsumer = eventSink::tryEmitNext;
            try {
                AgentRunSupport.publish(eventConsumer, AgentEventType.STARTED, sessionId, 0, null, null, null);
                // 这里拼接的是公开聊天记录，节点恢复仍从已领取实例的快照取数据。
                CheckpointState previous = start.getCheckpointState();
                List<Message> history = new ArrayList<>(previous.executionState().messages());
                history.add(new UserMessage(message));
                CheckpointState resumed = new CheckpointState(new CheckpointState.AgentExecutionState(history, null), previous.businessData());
                // 图节点直接提问时预留回执位置；ReAct 节点通过共享序号保存回执。
                int messageSequence = start.getWorkflowBinding().snapshot().activeReactState() == null ? 2 : 1;
                drive(identity, sessionId, toolContextValues, start.getRunId(), resumed, start.getWorkflowBinding(), eventConsumer, messageSequence, 1);
            } finally {
                eventSink.tryEmitComplete();
            }
        }));
        return eventSink.asFlux();
    }

    private void drive(AccountIdentity identity, String sessionId, Map<String, Object> toolContextValues,
            String runId, CheckpointState conversationCheckpoint, WorkflowBinding currentWorkflowBinding,
            Consumer<AgentEvent> eventConsumer, int messageSequence, int initialModelIteration) {
        AtomicInteger nextMessageSequence = new AtomicInteger(messageSequence);
        AtomicInteger runModelIteration = new AtomicInteger(initialModelIteration);
        try {
            Function<ReactAgent, WorkflowNodeContext.ReactNodeRunner> reactRunnerFactory = agent -> agent.nodeRunner(identity, sessionId, runId,
                    toolContextValues, eventConsumer, nextMessageSequence, runModelIteration);
            while (true) {
                // 一次推进只执行当前快照指向的节点或恢复它，不从图的起点重放。
                WorkflowSnapshot nextWorkflowSnapshot = driver.step(currentWorkflowBinding.snapshot(), toolContextValues, reactRunnerFactory);
                if (nextWorkflowSnapshot.pendingQuestion() != null || WorkflowGraph.END.equals(nextWorkflowSnapshot.nodeId())) {
                    PendingQuestion question = nextWorkflowSnapshot.pendingQuestion();
                    String text = question == null ? (String) nextWorkflowSnapshot.businessData().get("result") : null;
                    boolean directQuestion = question != null && nextWorkflowSnapshot.activeReactState() == null;
                    AssistantMessage answer;
                    if (question == null) {
                        answer = new AssistantMessage(text);
                    } else if (directQuestion) {
                        answer = ConversationTranscript.workflowQuestion(question);
                    } else {
                        // ReAct 节点已经保存原工具批次，等待点只提交工作流状态。
                        answer = new AssistantMessage("");
                    }
                    List<Message> history = new ArrayList<>(conversationCheckpoint.executionState().messages());
                    // 模型聊天上下文保留问题正文，公开历史单独保存工具调用。
                    history.add(question == null ? answer : new AssistantMessage(question.questionText()));
                    CheckpointState visible = new CheckpointState(new CheckpointState.AgentExecutionState(history, null),
                            conversationCheckpoint.businessData());
                    // 一次提交公开回复、聊天快照和工作流等待/结束状态，再通知前端。
                    conversationStore.finishWorkflow(identity, runId, currentWorkflowBinding, nextWorkflowSnapshot, visible, nextMessageSequence.get(), runModelIteration.get(), answer);
                    if (question == null) {
                        AgentRunSupport.publish(eventConsumer, AgentEventType.MODEL_COMPLETED, sessionId, runModelIteration.get(), text, null, null);
                    } else if (directQuestion) {
                        AssistantMessage.ToolCall call = answer.getToolCalls().get(0);
                        AgentRunSupport.publish(eventConsumer, AgentEventType.TOOL_STARTED, sessionId, runModelIteration.get(), null,
                                new AgentToolCall(call.id(), call.name(), call.arguments(), null, false, null), null);
                    }
                    eventConsumer.accept(new AgentEvent(AgentEventType.COMPLETED, sessionId, runModelIteration.get(), text, null,
                            AgentTerminalStatus.COMPLETED, question));
                    return;
                }
                // 先保存下一节点的快照和版本，再开始下一次推进。
                currentWorkflowBinding = conversationStore.advanceWorkflow(identity, runId, currentWorkflowBinding, nextWorkflowSnapshot);
            }
        } catch (ToolScopeChangedException failure) {
            // 恢复工具范围不满足时归还待答，不能用新配置贸然执行剩余工具。
            conversationStore.rejectWorkflowResume(identity, runId, currentWorkflowBinding, failure.getMessage());
            AgentRunSupport.publish(eventConsumer, AgentEventType.ERROR, sessionId, initialModelIteration,
                    failure.getMessage(), null, AgentTerminalStatus.FAILED);
        } catch (ReactIterationLimitException limit) {
            conversationStore.finishWorkflowIncomplete(identity, runId, currentWorkflowBinding, ConversationRunStatus.ITERATION_LIMIT, limit.getMessage(),
                    nextMessageSequence.get(), runModelIteration.get());
            AgentRunSupport.publish(eventConsumer, AgentEventType.COMPLETED, sessionId, runModelIteration.get(), null, null,
                    AgentTerminalStatus.ITERATION_LIMIT);
        } catch (RuntimeException failure) {
            AgentRunSupport.logFailure(failure);
            String note = "工作流执行中断，已保存的草稿可以继续核对。";
            conversationStore.finishWorkflowIncomplete(identity, runId, currentWorkflowBinding, ConversationRunStatus.FAILED, note, nextMessageSequence.get(), runModelIteration.get());
            AgentRunSupport.publish(eventConsumer, AgentEventType.ERROR, sessionId, runModelIteration.get(), note, null, AgentTerminalStatus.FAILED);
        }
    }
}
