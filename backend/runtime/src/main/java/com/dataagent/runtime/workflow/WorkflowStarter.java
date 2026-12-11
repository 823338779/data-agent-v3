package com.dataagent.runtime.workflow;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventType;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.model.agent.AgentToolCall;
import com.dataagent.model.chat.PendingQuestion;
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
import com.dataagent.runtime.persistence.ConversationStore;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.util.Assert;

/** 统一的工作流启动与推进器，负责将聊天交接或待答恢复路由到对应工作流图并驱动节点执行。 */
public final class WorkflowStarter {
    private final ConversationStore conversationStore;
    private final Map<String, WorkflowGraph> graphsByName;
    private final WorkflowDriver driver;

    public WorkflowStarter(ConversationStore conversationStore, List<WorkflowGraph> graphs) {
        this.conversationStore = conversationStore;
        Map<String, WorkflowGraph> lookup = new LinkedHashMap<>();
        graphs.forEach(graph -> lookup.put(graph.workflowName(), graph));
        this.graphsByName = Map.copyOf(lookup);
        this.driver = new WorkflowDriver(graphs.toArray(WorkflowGraph[]::new));
    }

    /** 返回已注册工作流的“名称 → 用途说明”映射，供 startWorkFlow 工具生成目录。 */
    public Map<String, String> workflowDescriptions() {
        Map<String, String> descriptions = new LinkedHashMap<>();
        graphsByName.forEach((name, graph) -> descriptions.put(name, graph.description()));
        return descriptions;
    }

    /** 顶层聊天命中 startWorkFlow 后，按工作流名路由并将已受理 Run 交接给目标工作流图继续推进。 */
    public void start(WorkflowHandoff handoff) {
        WorkflowGraph graph = graphsByName.get(handoff.workflowName());
        Assert.state(graph != null, "请选择当前运行已注册的工作流");
        String request = handoff.userMessage() + "\n已确认的对话上下文：" + handoff.confirmedRequest();
        WorkflowSnapshot initial = graph.start(Map.of("request", request));
        // 同一事务绑定当前 Run 并写入启动和未执行回执；成功后再发事件。
        WorkflowBinding binding = conversationStore.startWorkflow(handoff.identity(), handoff.sessionId(), handoff.runId(),
                initial, handoff.nextSequence(), handoff.modelIteration(), handoff.assistantMessageSequence(), handoff.receipts());
        List<Message> messages = handoff.admittedState().executionState().messages();
        AssistantMessage batch = (AssistantMessage) messages.get(messages.size() - 2);
        for (ToolResultPart receipt : handoff.receipts()) {
            AssistantMessage.ToolCall call = batch.getToolCalls().stream()
                    .filter(candidate -> candidate.id().equals(receipt.id())).findFirst().orElseThrow();
            AgentEventType eventType = receipt.attributes().containsKey(ConversationTranscript.TOOL_SKIPPED)
                    ? AgentEventType.TOOL_SKIPPED : AgentEventType.TOOL_COMPLETED;
            handoff.eventConsumer().accept(AgentEvent.tool(eventType, handoff.sessionId(), handoff.modelIteration(),
                    new AgentToolCall(call.id(), call.name(), call.arguments(),
                            receipt.toToolResponse().responseData(), false, null)));
        }
        drive(handoff.identity(), handoff.sessionId(), handoff.toolContextValues(), handoff.runId(),
                handoff.admittedState(), binding, handoff.eventConsumer(),
                handoff.nextSequence() + handoff.receipts().size(), handoff.modelIteration());
    }

    /** 恢复已暂停并被受理事务领取的工作流实例。 */
    public void resume(AccountIdentity identity, String sessionId, String message,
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

    /** 顶层聊天交接给工作流时传递的完整上下文。 */
    public record WorkflowHandoff(AccountIdentity identity, String sessionId, String runId, String userMessage,
            Map<String, Object> toolContextValues, Consumer<AgentEvent> eventConsumer, String workflowName,
            String confirmedRequest, int nextSequence, int modelIteration, CheckpointState admittedState,
            int assistantMessageSequence, List<ToolResultPart> receipts) {}
}
