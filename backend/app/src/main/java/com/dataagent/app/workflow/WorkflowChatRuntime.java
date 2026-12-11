package com.dataagent.app.workflow;

import com.dataagent.app.PostgresConversationStore;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventType;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.model.agent.AgentToolCall;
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
import com.dataagent.runtime.workflow.AbstractWorkflowDefinition;
import com.dataagent.runtime.workflow.WorkflowDriver;
import com.dataagent.runtime.workflow.WorkflowGraph;
import com.dataagent.runtime.workflow.WorkflowNodeContext;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.workflow.StartWorkflowTool;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

/** 在聊天已受理的 Run 内统一调度普通对话与业务工作流。 */
public final class WorkflowChatRuntime {
    private final PostgresConversationStore conversationStore;
    private final ReactAgent chatAgent;
    private final List<WorkflowGraph> graphs;
    private final WorkflowDriver driver;

    public WorkflowChatRuntime(PostgresConversationStore conversationStore, List<AbstractWorkflowDefinition> definitions,
            Supplier<ReactAgent.Builder> agentBuilderFactory, List<ToolCallback> tools) {
        this.conversationStore = conversationStore;
        this.graphs = agentBuilderFactory == null ? List.of()
                : definitions.stream().map(definition -> definition.build(agentBuilderFactory)).toList();
        this.driver = new WorkflowDriver(graphs.toArray(WorkflowGraph[]::new));
        List<ToolCallback> callbacks = new ArrayList<>(tools.stream()
                .sorted(Comparator.comparing(tool -> tool.getToolDefinition().name())).toList());
        callbacks.add(new AskUserTool());
        if (!graphs.isEmpty()) {
            Map<String, String> descriptions = new LinkedHashMap<>();
            graphs.forEach(graph -> descriptions.put(graph.workflowName(), graph.description()));
            callbacks.add(new StartWorkflowTool(descriptions));
        }
        this.chatAgent = agentBuilderFactory == null ? null : agentBuilderFactory.get().tools(callbacks).build();
    }

    public boolean configured() {
        return chatAgent != null;
    }

    /** 在受理事务提交后启动事件流：未领取工作流时跑普通聊天，已领取工作流时恢复节点执行。 */
    public Flux<AgentEvent> stream(AccountIdentity identity, String sessionId, String message,
            QuestionReply questionReply, Map<String, Object> toolContextValues, RunStartContext start) {
        if (start.getWorkflowBinding() == null) {
            Map<String, ReactAgent.WorkflowStarter> workflows = buildWorkflowStarters(
                    identity, sessionId, message, toolContextValues, start.getRunId());
            return runAsync(eventConsumer -> chatAgent.runChat(
                    identity, message, sessionId, toolContextValues, questionReply, start, eventConsumer, workflows));
        }
        return runAsync(eventConsumer -> resumeWorkflow(
                identity, sessionId, message, toolContextValues, start, eventConsumer));
    }

    /** 统一的异步 SSE 事件流外壳：Run 由后台任务驱动，结束时统一关闭事件流。 */
    private static Flux<AgentEvent> runAsync(Consumer<Consumer<AgentEvent>> task) {
        Sinks.Many<AgentEvent> eventSink = Sinks.many().unicast().onBackpressureBuffer();
        Schedulers.boundedElastic().schedule(() -> {
            try {
                task.accept(eventSink::tryEmitNext);
            } finally {
                eventSink.tryEmitComplete();
            }
        });
        return eventSink.asFlux();
    }

    private Map<String, ReactAgent.WorkflowStarter> buildWorkflowStarters(AccountIdentity identity, String sessionId,
            String message, Map<String, Object> toolContextValues, String runId) {
        Map<String, ReactAgent.WorkflowStarter> workflows = new LinkedHashMap<>();
        for (WorkflowGraph graph : graphs) {
            workflows.put(graph.workflowName(), (confirmed, eventConsumer, messageSequence, initialModelIteration,
                    admittedState, assistantMessageSequence, receipts) -> handoffToWorkflow(
                    graph, identity, sessionId, runId, message, confirmed, toolContextValues, eventConsumer,
                    messageSequence, initialModelIteration, admittedState, assistantMessageSequence, receipts));
        }
        return workflows;
    }

    /** 顶层聊天命中 startWorkFlow 后，将已受理 Run 交接给目标工作流图继续推进。 */
    private void handoffToWorkflow(WorkflowGraph graph, AccountIdentity identity, String sessionId, String runId,
            String message, String confirmed, Map<String, Object> toolContextValues, Consumer<AgentEvent> eventConsumer,
            int messageSequence, int initialModelIteration, CheckpointState admittedState,
            int assistantMessageSequence, List<ToolResultPart> receipts) {
        String request = message + "\n已确认的对话上下文：" + confirmed;
        WorkflowSnapshot initial = graph.start(Map.of("request", request));
        // 同一事务绑定当前 Run 并写入启动和未执行回执；成功后再发事件。
        WorkflowBinding binding = conversationStore.startWorkflow(identity, sessionId, runId, initial,
                messageSequence, initialModelIteration, assistantMessageSequence, receipts);
        List<Message> messages = admittedState.executionState().messages();
        AssistantMessage batch = (AssistantMessage) messages.get(messages.size() - 2);
        for (ToolResultPart receipt : receipts) {
            AssistantMessage.ToolCall call = batch.getToolCalls().stream()
                    .filter(candidate -> candidate.id().equals(receipt.id())).findFirst().orElseThrow();
            AgentEventType eventType = receipt.attributes().containsKey(ConversationTranscript.TOOL_SKIPPED)
                    ? AgentEventType.TOOL_SKIPPED : AgentEventType.TOOL_COMPLETED;
            eventConsumer.accept(AgentEvent.tool(eventType, sessionId, initialModelIteration,
                    new AgentToolCall(call.id(), call.name(), call.arguments(),
                            receipt.toToolResponse().responseData(), false, null)));
        }
        drive(identity, sessionId, toolContextValues, runId, admittedState, binding,
                eventConsumer, messageSequence + receipts.size(), initialModelIteration);
    }

    /** 恢复已暂停并被受理事务领取的工作流实例。 */
    private void resumeWorkflow(AccountIdentity identity, String sessionId, String message,
            Map<String, Object> toolContextValues, RunStartContext start, Consumer<AgentEvent> eventConsumer) {
        eventConsumer.accept(AgentEvent.started(sessionId));
        CheckpointState previous = start.getCheckpointState();
        List<Message> history = new ArrayList<>(previous.executionState().messages());
        history.add(new UserMessage(message));
        CheckpointState resumed = new CheckpointState(new CheckpointState.AgentExecutionState(history, null), previous.businessData());
        // 图节点直接提问时预留回执位置；ReAct 节点通过共享序号保存回执。
        int messageSequence = start.getWorkflowBinding().snapshot().activeReactState() == null ? 2 : 1;
        drive(identity, sessionId, toolContextValues, start.getRunId(), resumed, start.getWorkflowBinding(),
                eventConsumer, messageSequence, 1);
    }

    private void drive(AccountIdentity identity, String sessionId, Map<String, Object> toolContextValues,
            String runId, CheckpointState conversationCheckpoint, WorkflowBinding currentWorkflowBinding,
            Consumer<AgentEvent> eventConsumer, int messageSequence, int initialModelIteration) {
        AtomicInteger nextMessageSequence = new AtomicInteger(messageSequence);
        AtomicInteger runModelIteration = new AtomicInteger(initialModelIteration);
        try {
            Function<ReactAgent, WorkflowNodeContext.ReactNodeRunner> reactRunnerFactory = agent -> agent.nodeRunner(
                    identity, sessionId, runId, toolContextValues, eventConsumer, nextMessageSequence, runModelIteration);
            while (true) {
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
                        answer = new AssistantMessage("");
                    }
                    List<Message> history = new ArrayList<>(conversationCheckpoint.executionState().messages());
                    history.add(question == null ? answer : new AssistantMessage(question.questionText()));
                    CheckpointState visible = new CheckpointState(new CheckpointState.AgentExecutionState(history, null),
                            conversationCheckpoint.businessData());
                    conversationStore.finishWorkflow(identity, runId, currentWorkflowBinding, nextWorkflowSnapshot,
                            visible, nextMessageSequence.get(), runModelIteration.get(), answer);
                    if (question == null) {
                        eventConsumer.accept(AgentEvent.modelCompleted(sessionId, runModelIteration.get(), text));
                    } else if (directQuestion) {
                        AssistantMessage.ToolCall call = answer.getToolCalls().get(0);
                        eventConsumer.accept(AgentEvent.tool(AgentEventType.TOOL_STARTED, sessionId, runModelIteration.get(),
                                new AgentToolCall(call.id(), call.name(), call.arguments(), null, false, null)));
                    }
                    eventConsumer.accept(AgentEvent.completed(sessionId, runModelIteration.get(), text,
                            AgentTerminalStatus.COMPLETED, question));
                    return;
                }
                currentWorkflowBinding = conversationStore.advanceWorkflow(identity, runId, currentWorkflowBinding, nextWorkflowSnapshot);
            }
        } catch (ToolScopeChangedException failure) {
            conversationStore.rejectWorkflowResume(identity, runId, currentWorkflowBinding, failure.getMessage());
            eventConsumer.accept(AgentEvent.error(sessionId, initialModelIteration, failure.getMessage()));
        } catch (ReactIterationLimitException limit) {
            conversationStore.finishWorkflowIncomplete(identity, runId, currentWorkflowBinding, ConversationRunStatus.ITERATION_LIMIT,
                    limit.getMessage(), nextMessageSequence.get(), runModelIteration.get());
            eventConsumer.accept(AgentEvent.completed(sessionId, runModelIteration.get(), null,
                    AgentTerminalStatus.ITERATION_LIMIT, null));
        } catch (RuntimeException failure) {
            AgentRunSupport.logFailure(failure);
            String note = "工作流执行中断，已保存的草稿可以继续核对。";
            conversationStore.finishWorkflowIncomplete(identity, runId, currentWorkflowBinding, ConversationRunStatus.FAILED,
                    note, nextMessageSequence.get(), runModelIteration.get());
            eventConsumer.accept(AgentEvent.error(sessionId, runModelIteration.get(), note));
        }
    }
}
