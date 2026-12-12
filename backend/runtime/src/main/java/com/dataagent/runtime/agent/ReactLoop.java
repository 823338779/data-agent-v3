package com.dataagent.runtime.agent;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.agent.ModelCallResult;
import com.dataagent.model.agent.ReactLoopOutcome;
import com.dataagent.model.exception.ReactIterationLimitException;
import com.dataagent.model.exception.ToolScopeChangedException;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.tool.WorkflowHandoffToolBatch;
import com.dataagent.model.tool.AwaitingUserInputToolBatch;
import com.dataagent.model.tool.CompletedToolBatch;
import com.dataagent.model.workflow.WorkflowHandoff;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.model.workflow.WorkflowReactState;
import com.dataagent.model.workflow.WorkflowUserAnswer;
import com.dataagent.runtime.helper.AgentRunSupport;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.hook.AgentHook;
import com.dataagent.runtime.hook.Hook;
import com.dataagent.runtime.hook.ModelHook;
import com.dataagent.model.exception.StaleQuestionReplyException;
import com.dataagent.model.tool.ToolBatchOutcome;
import com.dataagent.model.tool.ToolCallLifecycle;
import com.dataagent.model.tool.ToolCallLifecycleListener;
import com.dataagent.model.workflow.ReactNodeOutcome;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

/** 已受理 Run 的一次 ReAct 执行，聊天与图内访问共用模型、Hook 和工具批次语义。 */
public final class ReactLoop {
    private static final int MAX_MODEL_ITERATIONS = 100;
    private static final String RUN_FAILED = "本轮未完成，请检查模型或对话存储后重试。";

    private final ReactAgent agent;
    private final RunExecution execution;
    private final List<ToolCallback> tools;
    private final Map<String, ToolCallback> toolsByName;
    private final AgentRunContext baseContext;
    private final StringBuffer pendingAssistantText = new StringBuffer();
    private int modelIteration;

    public ReactLoop(ReactAgent agent, RunExecution execution, List<ToolCallback> tools, Map<String, ToolCallback> toolsByName) {
        this.agent = agent;
        this.execution = execution;
        this.tools = tools;
        this.toolsByName = toolsByName;
        this.baseContext = new AgentRunContext(execution.sessionId(), execution.runId(), agent.agentName, 0, 0, execution.toolContext());
    }

    /** 顶层聊天主入口：恢复快照、处理澄清答复、驱动模型迭代，并落库终态或交接工作流。 */
    void chat(String input, QuestionReply questionReply, RunStartContext start, Instant receivedAt) {
        try {
            AgentState state = ConversationTranscript.restoreState(start.getCheckpointState());
            if (!start.isCheckpointRestored() && StringUtils.hasText(agent.systemPrompt)) {
                state.appendMessage(new SystemMessage(agent.systemPrompt));
            }
            if (state.pendingQuestion() == null) state.appendMessage(new UserMessage(input));
            execution.publish(AgentEvent.started(execution.sessionId()));
            runHooks(agent.hooks, AgentHook.class, hook -> hook.beforeAgent(state, baseContext));

            ReactLoopOutcome outcome = state.getPendingToolBatch() == null ? null
                    : resume(state, start.getCheckpointState().executionState().messages(),
                            state.getPendingToolBatch(), questionReply, input, receivedAt.toString());
            if (outcome == null) outcome = doReact(state);

            if (outcome == null) {
                finishAtIterationLimit();
            } else if (outcome.workflowHandoff() != null) {
                Assert.state(agent.workflowStarter != null, "当前运行未配置工作流启动器");
                runHooks(agent.afterHooks, AgentHook.class, hook -> hook.afterAgent(state, baseContext.withModelIteration(modelIteration)));
                WorkflowHandoffToolBatch startWorkflow = outcome.workflowHandoff();
                agent.workflowStarter.start(new WorkflowHandoff(
                        execution.identity(), execution.sessionId(), execution.runId(), input,
                        execution.toolContext(), execution.eventConsumer(),
                        startWorkflow.workflowName(), startWorkflow.confirmedRequest(), execution.currentSequence(),
                        modelIteration, ConversationTranscript.checkpoint(state), outcome.assistantMessageSequence(), outcome.uncommittedReceipts()));
            } else {
                AssistantMessage reply = outcome.assistantMessage();
                agent.conversationStore.finishCompleted(execution.identity(), execution.runId(),
                        execution.currentSequence(), modelIteration, ConversationTranscript.checkpoint(state), reply);
                execution.publish(AgentEvent.modelCompleted(execution.sessionId(), modelIteration, reply.getText()));
                execution.publish(AgentEvent.completed(execution.sessionId(), modelIteration, reply.getText(),
                        AgentTerminalStatus.COMPLETED, state.pendingQuestion()));
            }
        } catch (RuntimeException failure) {
            AgentRunSupport.logFailure(failure);
            String note = failure instanceof ToolScopeChangedException ? failure.getMessage() : RUN_FAILED;
            finishAbnormally(ConversationRunStatus.FAILED, note);
            execution.publish(AgentEvent.error(execution.sessionId(), modelIteration, note));
        }
    }

    /** 工作流节点子执行入口：从节点帧恢复或初始化消息，返回节点产出或新的待答断点。 */
    public ReactNodeOutcome run(WorkflowReactState frame, WorkflowUserAnswer answer, String input) {
        modelIteration = frame.modelIterationCount();
        AgentState state = new AgentState(frame.messages());
        if (frame.messages().isEmpty()) {
            state.appendMessage(new SystemMessage(agent.systemPrompt));
            state.appendMessage(new UserMessage(input));
            runHooks(agent.hooks, AgentHook.class, hook -> hook.beforeAgent(state, baseContext.withModelIteration(modelIteration)));
        }
        ReactLoopOutcome outcome = frame.pendingToolBatch() == null ? null
                : resume(state, frame.messages(), frame.pendingToolBatch(), answer.questionReply(), answer.answerText(), answer.receivedAt());
        if (outcome == null) outcome = doReact(state);
        if (outcome == null) throw new ReactIterationLimitException(modelIteration);
        if (state.getPendingToolBatch() == null) return new ReactNodeOutcome(outcome.assistantMessage().getText(), null, null);
        return new ReactNodeOutcome(null, new WorkflowReactState(frame.nodeVisitId(), agent.agentName, state.messages(),
                modelIteration, state.getPendingToolBatch()), state.pendingQuestion());
    }

    /** 恢复因 ask_user 暂停的工具批次：校验回答匹配、补齐提问回执并继续执行同一批次的剩余工具。 */
    private ReactLoopOutcome resume(AgentState state, List<Message> history, PendingToolBatch pending,
            QuestionReply questionReply, String text, String receivedAt) {
        if (!pending.pendingQuestion().matches(questionReply)) throw new StaleQuestionReplyException();
        Assert.hasText(text, "用户回答不能为空");
        AssistantMessage toolCallMessage = (AssistantMessage) history.get(history.size() - 1);
        pending.verifyAgainst(toolCallMessage);

        List<AssistantMessage.ToolCall> calls = toolCallMessage.getToolCalls();
        List<ToolResultPart> completedReceipts = new ArrayList<>(pending.completedReceipts());
        int questionIndex = completedReceipts.size();
        List<AssistantMessage.ToolCall> remainingToolCalls = calls.subList(questionIndex + 1, calls.size());
        ToolCallingChatOptions options = remainingToolCalls.isEmpty() ? options() : resumedOptions(pending.allowedToolNames(), remainingToolCalls);

        completedReceipts.add(ConversationTranscript.toolResult(calls.get(questionIndex), text));
        ToolBatchOrigin location = pending.originRunId() == null ? null
                : new ToolBatchOrigin(pending.originRunId(), pending.originAssistantMessageSequence());
        if (location != null) {
            appendTool(location.originAssistantMessageSequence(), located(completedReceipts.get(completedReceipts.size() - 1), location), 0);
        }

        state.setPendingToolBatch(null);
        state.replaceMessages(history);
        if (remainingToolCalls.isEmpty()) {
            insertReceipts(state, toolCallMessage, ToolResponseMessage.builder().results(completedReceipts)
                    .metadata(receivedAt == null ? Map.of() : Map.of("receivedAt", receivedAt)).build());
            return null;
        }
        if (location == null) {
            int messageSequence = appendAssistant(AssistantMessage.builder().toolCalls(remainingToolCalls).build());
            location = new ToolBatchOrigin(execution.runId(), messageSequence);
        }
        return executeBatch(state, toolCallMessage, options, completedReceipts, location, receivedAt);
    }

    /** 恢复待答批次时，按暂停时记录的工具白名单过滤当前可用工具并校验剩余调用均仍合法。 */
    private ToolCallingChatOptions resumedOptions(List<String> allowedNames, List<AssistantMessage.ToolCall> calls) {
        if (allowedNames == null) {
            throw new ToolScopeChangedException("待答批次缺少有效的原始工具范围");
        }
        ToolCallingChatOptions options = options();
        List<ToolCallback> available = options.getToolCallbacks().stream()
                .filter(tool -> allowedNames.contains(tool.getToolDefinition().name())).toList();
        for (AssistantMessage.ToolCall call : calls) {
            if (available.stream().noneMatch(tool -> tool.getToolDefinition().name().equals(call.name()))) {
                throw new ToolScopeChangedException("待答批次的工具范围已变化：" + call.name());
            }
        }
        return options.mutate().toolCallbacks(available).build();
    }

    /** 基于模型默认选项、当前 Agent 工具列表与运行上下文构建本次请求的工具调用选项。 */
    private ToolCallingChatOptions options() {
        ToolCallingChatOptions defaults = (ToolCallingChatOptions) agent.chatModel.getOptions();
        ToolCallingChatOptions.Builder<?> builder = defaults == null ? ToolCallingChatOptions.builder() : defaults.mutate();
        return builder.toolCallbacks(tools)
                .toolContext(execution.toolContext())
                .toolContext(AgentRunContext.AGENT_NAME, agent.agentName)
                .toolContext(AgentRunContext.SESSION_ID, execution.sessionId())
                .build();
    }

    /** 拦截器仅能裁剪已声明的工具名称，实现与核心上下文始终来自 Agent。 */
    private ToolCallingChatOptions limitTools(ToolCallingChatOptions options) {
        ToolCallingChatOptions source = options == null ? ToolCallingChatOptions.builder().build() : options;
        List<ToolCallback> candidates = source.getToolCallbacks() == null ? List.of() : source.getToolCallbacks();
        List<ToolCallback> selected = candidates.stream().map(tool -> tool.getToolDefinition().name())
                .distinct().filter(toolsByName::containsKey).map(toolsByName::get).toList();
        Map<String, Object> context = new LinkedHashMap<>(execution.toolContext());
        if (source.getToolContext() != null) context.putAll(source.getToolContext());
        context.put(AgentRunContext.AGENT_NAME, agent.agentName);
        context.put(AgentRunContext.SESSION_ID, execution.sessionId());
        return source.mutate().toolCallbacks(selected).toolContext(context).build();
    }

    /** 核心 ReAct 迭代循环：交替执行“模型推理 → 校验工具 → 执行工具批次”。 */
    private ReactLoopOutcome doReact(AgentState state) {
        while (modelIteration < MAX_MODEL_ITERATIONS) {
            AgentRunContext nextContext = baseContext.withModelIteration(modelIteration + 1);
            ToolCallingChatOptions options = options();
            runHooks(agent.hooks, ModelHook.class, hook -> hook.beforeModel(state, options, nextContext));

            AgentRunContext callContext = baseContext.withModelIteration(++modelIteration);
            execution.onModelIterationStarted();
            execution.publish(AgentEvent.modelStarted(execution.sessionId(), modelIteration));

            ModelCallResult result = agent.modelStreamCaller.call(
                    new Prompt(state.messages(), options), callContext, state.getBusinessData(), this::limitTools, this::publishText);
            state.appendMessage(result.reply());

            AgentRunContext completedContext = baseContext.withModelIteration(modelIteration);
            runHooks(agent.afterHooks, ModelHook.class, hook -> hook.afterModel(state, completedContext));

            AssistantMessage reply = latestAssistant(state);
            agent.toolBatchExecutor.validateToolCalls(reply);
            requireAvailableTools(reply.getToolCalls(), result.effectiveOptions().getToolCallbacks());

            if (!reply.hasToolCalls()) {
                runHooks(agent.afterHooks, AgentHook.class, hook -> hook.afterAgent(state, completedContext));
                return new ReactLoopOutcome(latestAssistant(state));
            }

            int messageSequence = appendAssistant(reply);
            execution.publish(AgentEvent.modelCompleted(execution.sessionId(), modelIteration, reply.getText()));
            ReactLoopOutcome paused = executeBatch(state, reply, result.effectiveOptions(),
                    new ArrayList<>(), new ToolBatchOrigin(execution.runId(), messageSequence), null);
            if (paused != null) return paused;
        }
        return null;
    }

    /** 执行一个助手消息中的剩余工具调用，并根据批次结果回写消息、进入待答暂停或触发工作流交接。 */
    private ReactLoopOutcome executeBatch(AgentState state, AssistantMessage toolCallMessage, ToolCallingChatOptions options,
            List<ToolResultPart> completedReceipts, ToolBatchOrigin location, String receivedAt) {
        List<AssistantMessage.ToolCall> calls = toolCallMessage.getToolCalls();
        List<AssistantMessage.ToolCall> remainingToolCalls = calls.subList(completedReceipts.size(), calls.size());
        Map<String, ToolCallback> availableToolsByName = new LinkedHashMap<>();
        for (ToolCallback tool : options.getToolCallbacks()) {
            availableToolsByName.put(tool.getToolDefinition().name(), tool);
        }
        Map<String, Object> mergedContext = new LinkedHashMap<>(execution.toolContext());
        if (options.getToolContext() != null) mergedContext.putAll(options.getToolContext());
        AgentRunContext batchContext = new AgentRunContext(
                execution.sessionId(), execution.runId(), agent.agentName, modelIteration,
                location.originAssistantMessageSequence(), mergedContext);

        ToolBatchOutcome outcome = agent.toolBatchExecutor.executeBatch(
                remainingToolCalls, availableToolsByName, agent.toolInterceptors, batchContext, state, lifecycle(location));

        if (outcome instanceof CompletedToolBatch completed) {
            completedReceipts.addAll(completed.completedReceipts());
            insertReceipts(state, toolCallMessage, ToolResponseMessage.builder().results(completedReceipts)
                    .metadata(receivedAt == null ? Map.of() : Map.of("receivedAt", receivedAt)).build());
            return null;
        }
        if (outcome instanceof AwaitingUserInputToolBatch needUserInput) {
            completedReceipts.addAll(needUserInput.completedReceipts());
            return pause(state, toolCallMessage, options, completedReceipts, needUserInput.pendingQuestion(), location);
        }
        WorkflowHandoffToolBatch startWorkflow = (WorkflowHandoffToolBatch) outcome;
        completedReceipts.addAll(startWorkflow.completedReceipts());
        List<ToolResultPart> uncommittedReceipts = new ArrayList<>();
        uncommittedReceipts.add(ConversationTranscript.toolResult(startWorkflow.call(), "工作流已启动"));
        for (AssistantMessage.ToolCall call : calls.subList(completedReceipts.size() + 1, calls.size())) {
            uncommittedReceipts.add(new ToolResultPart(call.id(), call.name(), List.of(TextPart.of("工作流已接管，本次未执行")),
                    false, null, Map.of(ConversationTranscript.TOOL_SKIPPED, "true")));
        }
        completedReceipts.addAll(uncommittedReceipts);
        insertReceipts(state, toolCallMessage, ToolResponseMessage.builder().results(completedReceipts).build());
        return new ReactLoopOutcome(toolCallMessage, startWorkflow, location.originAssistantMessageSequence(),
                uncommittedReceipts.stream().map(receipt -> located(receipt, location)).toList());
    }

    /** 构造待答断点并挂起当前循环；顶层聊天会将提问文本渲染为可见回复，同时保留内部完整调用批次供恢复。 */
    private ReactLoopOutcome pause(AgentState state, AssistantMessage toolCallMessage, ToolCallingChatOptions options,
            List<ToolResultPart> completedReceipts, PendingQuestion question, ToolBatchOrigin location) {
        List<String> allowedToolNames = options.getToolCallbacks().stream().map(tool -> tool.getToolDefinition().name()).toList();
        state.setPendingToolBatch(new PendingToolBatch(question, completedReceipts, allowedToolNames,
                location.originRunId(), location.originAssistantMessageSequence()));
        if (execution.workflowNodeExecution()) {
            return new ReactLoopOutcome(toolCallMessage);
        }
        String questionText = toolCallMessage.getText().isBlank()
                ? question.questionText() : toolCallMessage.getText() + "\n" + question.questionText();
        AssistantMessage visibleAssistantMessage = new AssistantMessage(questionText);
        boolean hasAgentHook = agent.afterHooks.stream().anyMatch(AgentHook.class::isInstance);
        if (!hasAgentHook) {
            return new ReactLoopOutcome(visibleAssistantMessage);
        }
        List<Message> suspendedMessages = state.messages();
        List<Message> displayMessages = new ArrayList<>(suspendedMessages);
        displayMessages.set(displayMessages.lastIndexOf(toolCallMessage), visibleAssistantMessage);
        state.replaceMessages(displayMessages);
        runHooks(agent.afterHooks, AgentHook.class, hook -> hook.afterAgent(state, baseContext.withModelIteration(modelIteration)));
        AssistantMessage finalVisible = latestAssistant(state);
        state.replaceMessages(suspendedMessages);
        return new ReactLoopOutcome(finalVisible);
    }

    private ToolCallLifecycle lifecycle(ToolBatchOrigin location) {
        List<ToolCallLifecycleListener> listeners = new ArrayList<>(agent.toolCallListeners);
        listeners.add(AgentRunSupport.sseToolListener(execution.eventConsumer()));
        return new ToolCallLifecycle(listeners, agent.toolExecutionExceptionProcessor,
                (receipt, duration) -> appendTool(location.originAssistantMessageSequence(), located(receipt, location), duration));
    }

    private ToolResultPart located(ToolResultPart receipt, ToolBatchOrigin location) {
        if (execution.runId().equals(location.originRunId())) return receipt;
        Map<String, String> attributes = new LinkedHashMap<>(receipt.attributes());
        attributes.put(ConversationTranscript.TOOL_ORIGIN_RUN, location.originRunId());
        return receipt.withAttributes(attributes);
    }

    private void insertReceipts(AgentState state, AssistantMessage toolCallMessage, ToolResponseMessage receipts) {
        List<Message> updated = new ArrayList<>(state.messages());
        updated.add(updated.lastIndexOf(toolCallMessage) + 1, receipts);
        state.replaceMessages(updated);
    }

    private static void requireAvailableTools(List<AssistantMessage.ToolCall> calls, List<ToolCallback> availableToolCallbacks) {
        for (AssistantMessage.ToolCall call : calls) {
            Assert.isTrue(availableToolCallbacks.stream().anyMatch(t -> t.getToolDefinition().name().equals(call.name())),
                    () -> "工具批次包含未提供的工具：" + call.name());
        }
    }

    private void finishAtIterationLimit() {
        finishIncomplete(ConversationRunStatus.ITERATION_LIMIT, ReactIterationLimitException.ITERATION_LIMIT_MESSAGE);
        execution.publish(AgentEvent.completed(execution.sessionId(), modelIteration, null,
                AgentTerminalStatus.ITERATION_LIMIT, null));
    }

    private void publishText(String text) {
        pendingAssistantText.append(text);
        execution.publish(AgentEvent.textDelta(execution.sessionId(), modelIteration, text));
    }

    private <T extends Hook> void runHooks(List<Hook> orderedHooks, Class<T> hookType, Consumer<T> callback) {
        for (Hook hook : orderedHooks) {
            if (hookType.isInstance(hook)) {
                callback.accept(hookType.cast(hook));
            }
        }
    }

    private AssistantMessage latestAssistant(AgentState state) {
        List<Message> messages = state.messages();
        for (int index = messages.size() - 1; index >= 0; index--) {
            if (messages.get(index) instanceof AssistantMessage assistant) return assistant;
        }
        throw new IllegalStateException("Hook 更新后的状态缺少助手消息");
    }

    private void finishAbnormally(ConversationRunStatus status, String note) {
        try {
            finishIncomplete(status, note);
        } catch (RuntimeException failure) {
            AgentRunSupport.logFailure(failure);
        }
    }

    private int appendAssistant(AssistantMessage message) {
        int assistantMessageSequence = execution.currentSequence();
        agent.conversationStore.appendAssistant(execution.identity(), execution.runId(), assistantMessageSequence,
                execution.persistenceIteration(modelIteration), message);
        execution.advanceSequence();
        pendingAssistantText.setLength(0);
        return assistantMessageSequence;
    }

    private void appendTool(int assistantMessageSequence, ToolResultPart receipt, long durationMs) {
        RunExecution.runUninterruptibly(() -> {
            agent.conversationStore.appendToolResult(
                    execution.identity(), execution.runId(), execution.currentSequence(),
                    execution.persistenceIteration(modelIteration), assistantMessageSequence, receipt, durationMs);
            execution.advanceSequence();
        });
    }

    private void finishIncomplete(ConversationRunStatus status, String note) {
        RunExecution.runUninterruptibly(() -> {
            AssistantMessage partialMessage = pendingAssistantText.isEmpty()
                    ? null : new AssistantMessage(pendingAssistantText.toString());
            agent.conversationStore.finishIncomplete(execution.identity(), execution.runId(), status, note,
                    execution.currentSequence(), modelIteration, partialMessage);
        });
    }

}
