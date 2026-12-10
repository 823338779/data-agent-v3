package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventType;
import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.model.workflow.WorkflowSnapshot.WorkflowUserAnswer;
import com.dataagent.model.workflow.WorkflowSnapshot.WorkflowReactState;
import com.dataagent.runtime.helper.AgentRunSupport;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.helper.ConversationSummarySupport;
import com.dataagent.runtime.hook.AgentHook;
import com.dataagent.runtime.hook.Hook;
import com.dataagent.runtime.hook.ModelHook;
import com.dataagent.runtime.interceptor.InterceptorChain;
import com.dataagent.runtime.toolexecutor.StaleQuestionReplyException;
import com.dataagent.runtime.toolexecutor.ToolBatchOutcome;
import com.dataagent.runtime.toolexecutor.ToolCallLifecycle;
import com.dataagent.runtime.toolexecutor.ToolCallLifecycleListener;
import com.dataagent.runtime.workflow.WorkflowNodeContext.ReactNodeOutcome;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.StreamingParts;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;

/** 已受理 Run 的一次 ReAct 执行，聊天与图内访问共用模型、Hook 和工具批次语义。 */
final class ReactLoop {
    private static final String RUN_FAILED = "本轮未完成，请检查模型或对话存储后重试。";
    private static final String MODEL_REQUEST_ID = "runtime.modelRequestId";
    private final ReactAgent agent;
    private final AccountIdentity identity;
    private final String sessionId;
    private final String runId;
    private final Map<String, Object> toolContext;
    private final Consumer<AgentEvent> eventConsumer;
    private final boolean workflowNodeExecution;
    private final List<ToolCallback> tools;
    private final AgentRunContext baseContext;
    private int modelIteration;
    private final AtomicInteger nextMessageSequence;
    private final AtomicInteger runModelIteration;
    private final StringBuffer pendingAssistantText = new StringBuffer();

    ReactLoop(ReactAgent agent, AccountIdentity identity, String sessionId, String runId, Map<String, Object> toolContext,
            Consumer<AgentEvent> eventConsumer, boolean workflowNodeExecution, List<ToolCallback> tools,
            AtomicInteger nextMessageSequence, AtomicInteger runModelIteration) {
        this.agent = agent;
        this.identity = identity;
        this.sessionId = sessionId;
        this.runId = runId;
        this.toolContext = toolContext;
        this.nextMessageSequence = nextMessageSequence;
        this.runModelIteration = runModelIteration;
        // 工作流负责向外发布自己的正文和终态，节点只透出工具进度。
        this.eventConsumer = !workflowNodeExecution ? eventConsumer : event -> {
            if (event.getEventType() == AgentEventType.TOOL_STARTED || event.getEventType() == AgentEventType.TOOL_COMPLETED
                    || event.getEventType() == AgentEventType.TOOL_SKIPPED) {
                event.setModelIteration(runModelIteration.get());
                eventConsumer.accept(event);
            }
        };
        this.workflowNodeExecution = workflowNodeExecution;
        this.tools = tools;
        this.baseContext = new AgentRunContext(sessionId, runId, agent.agentName, 0, 0, toolContext);
    }

    void chat(String input, QuestionReply questionReply, RunStartContext start, Instant receivedAt, Map<String, ReactAgent.WorkflowStarter> workflows) {
        try {
            AgentState state = new AgentState(start.getCheckpointState());
            // 系统提示词只在会话没有恢复快照时初始化，续答沿用已存消息。
            if (!start.isCheckpointRestored() && StringUtils.hasText(agent.systemPrompt)) {
                state.appendMessage(new SystemMessage(agent.systemPrompt));
            }
            // 澄清答复不是一条新的模型提问；恢复时它会作为原工具调用的回执。
            if (state.pendingQuestion() == null) state.appendMessage(new UserMessage(input));
            AgentRunSupport.publish(eventConsumer, AgentEventType.STARTED, sessionId, 0, null, null, null);
            runHooks(agent.hooks, AgentHook.class, hook -> hook.beforeAgent(state, baseContext));
            // 先处理已领取的待答批次，只有没有新暂停或接管时才进入模型循环。
            ReactLoopOutcome outcome = state.pendingToolBatch() == null ? null
                    : resume(state, start.getCheckpointState().executionState().messages(), state.pendingToolBatch(), questionReply, input, receivedAt.toString());
            if (outcome == null) outcome = iterate(state);
            if (outcome == null) {
                finishAtIterationLimit();
            } else if (outcome.workflowHandoff() != null) {
                // 顶层聊天把当前已受理 Run 交给工作流，不再走普通聊天的收尾分支。
                ToolBatchOutcome.WorkflowHandoff startWorkflow = outcome.workflowHandoff();
                ReactAgent.WorkflowStarter workflow = workflows.get(startWorkflow.workflowName());
                Assert.state(workflow != null, "请选择当前运行已注册的工作流");
                workflow.start(startWorkflow.confirmedRequest(), eventConsumer, nextMessageSequence.get(), modelIteration, state.checkpoint(),
                        outcome.assistantMessageSequence(), outcome.uncommittedReceipts());
            } else {
                AssistantMessage reply = outcome.assistantMessage();
                // 先落库答复及快照，再发布终态；未提交的待答问题不能出现在前端。
                agent.conversationStore.finishCompleted(identity, runId, nextMessageSequence.get(), modelIteration, state.checkpoint(), reply);
                AgentRunSupport.publish(eventConsumer, AgentEventType.MODEL_COMPLETED, sessionId, modelIteration, reply.getText(), null, null);
                eventConsumer.accept(new AgentEvent(AgentEventType.COMPLETED, sessionId, modelIteration, reply.getText(), null,
                        AgentTerminalStatus.COMPLETED, state.pendingQuestion()));
            }
        } catch (RuntimeException failure) {
            AgentRunSupport.logFailure(failure);
            String note = failure instanceof ToolScopeChangedException ? failure.getMessage() : RUN_FAILED;
            finishAbnormally(ConversationRunStatus.FAILED, note);
            AgentRunSupport.publish(eventConsumer, AgentEventType.ERROR, sessionId, modelIteration, note, null, AgentTerminalStatus.FAILED);
        }
    }

    ReactNodeOutcome run(WorkflowReactState frame, WorkflowUserAnswer answer, String input) {
        // 节点从当前访问的帧恢复模型轮次，用户回复不会重置迭代预算。
        modelIteration = frame.modelIterationCount();
        AgentState state = new AgentState(frame.messages());
        if (frame.messages().isEmpty()) {
            state.appendMessage(new SystemMessage(agent.systemPrompt));
            state.appendMessage(new UserMessage(input));
            runHooks(agent.hooks, AgentHook.class, hook -> hook.beforeAgent(state, baseContext.withModelIteration(modelIteration)));
        }
        ReactLoopOutcome outcome = frame.pendingToolBatch() == null ? null
                : resume(state, frame.messages(), frame.pendingToolBatch(), answer.questionReply(), answer.answerText(), answer.receivedAt());
        if (outcome == null) outcome = iterate(state);
        if (outcome == null) throw new ReactIterationLimitException(modelIteration);
        if (state.pendingToolBatch() == null) return new ReactNodeOutcome(outcome.assistantMessage().getText(), null, null);
        // 把节点消息、轮次和断点交给驱动器保存，不写成普通聊天的快照。
        return new ReactNodeOutcome(null, new WorkflowReactState(frame.nodeVisitId(), agent.agentName, state.messages(), modelIteration,
                state.pendingToolBatch()), state.pendingQuestion());
    }

    private ReactLoopOutcome resume(AgentState state, List<Message> history, PendingToolBatch pending, QuestionReply questionReply,
            String text, String receivedAt) {
        if (!pending.pendingQuestion().matches(questionReply)) throw new StaleQuestionReplyException();
        Assert.hasText(text, "用户回答不能为空");
        // 快照末尾是原工具批次，已完成的前序回执记录在断点里。
        AssistantMessage toolCallMessage = (AssistantMessage) history.get(history.size() - 1);
        pending.verifyAgainst(toolCallMessage);
        List<AssistantMessage.ToolCall> calls = toolCallMessage.getToolCalls();
        List<ToolResultPart> completedReceipts = new ArrayList<>(pending.completedReceipts());
        // 前序回执的数量就是提问调用的位置；回答补上提问回执，不重跑前序工具。
        int questionIndex = completedReceipts.size();
        List<AssistantMessage.ToolCall> remainingToolCalls = calls.subList(questionIndex + 1, calls.size());
        // 先验证后续工具仍在允许范围，再写入本次问答回执或调用工具。
        ToolCallingChatOptions options = remainingToolCalls.isEmpty() ? options() : resumedOptions(pending.allowedToolNames(), remainingToolCalls);
        completedReceipts.add(ConversationTranscript.toolResult(calls.get(questionIndex), text));
        // 回复 Run 中产生的回执仍指向原调用所在的 Run 和助手消息序号。
        ToolBatchOrigin location = pending.originRunId() == null ? null
                : new ToolBatchOrigin(pending.originRunId(), pending.originAssistantMessageSequence());
        if (location != null) appendTool(location.originAssistantMessageSequence(), located(completedReceipts.get(completedReceipts.size() - 1), location), 0);
        state.setPendingToolBatch(null);
        state.replaceMessages(history);
        // 提问已经是最后一个调用时，补齐批次响应即可，不再调用执行器。
        if (remainingToolCalls.isEmpty()) {
            insertReceipts(state, toolCallMessage, ToolResponseMessage.builder().results(completedReceipts)
                    .metadata(receivedAt == null ? Map.of() : Map.of("receivedAt", receivedAt)).build());
            return null;
        }
        if (location == null) {
            int messageSequence = appendAssistant(AssistantMessage.builder().toolCalls(remainingToolCalls).build());
            location = new ToolBatchOrigin(runId, messageSequence);
        }
        return executeBatch(state, toolCallMessage, options, completedReceipts, location, receivedAt);
    }

    private ToolCallingChatOptions resumedOptions(List<String> names, List<AssistantMessage.ToolCall> calls) {
        if (names == null) {
            throw new ToolScopeChangedException("待答批次缺少有效的原始工具范围");
        }
        // 从回复 Run 重新取上下文，只复用暂停时保存的工具名称范围。
        ToolCallingChatOptions options = options();
        List<ToolCallback> availableToolCallbacks = options.getToolCallbacks().stream()
                .filter(tool -> names.contains(tool.getToolDefinition().name())).toList();
        for (AssistantMessage.ToolCall call : calls) {
            if (availableToolCallbacks.stream().noneMatch(tool -> tool.getToolDefinition().name().equals(call.name()))) {
                throw new ToolScopeChangedException("待答批次的工具范围已变化：" + call.name());
            }
        }
        return options.mutate().toolCallbacks(availableToolCallbacks).build();
    }

    private ToolCallingChatOptions options() {
        ToolCallingChatOptions defaults = ModelRequest.toolOptions(agent.chatModel.getOptions());
        ToolCallingChatOptions.Builder<?> builder = defaults == null ? ToolCallingChatOptions.builder() : defaults.mutate();
        return builder.toolCallbacks(tools)
                .toolContext(toolContext).toolContext(AgentRunContext.AGENT_NAME, agent.agentName)
                .toolContext(AgentRunContext.SESSION_ID, sessionId).build();
    }

    /** 拦截器仅选择声明过的名称，定义和实现始终来自 Agent。 */
    private ToolCallingChatOptions limitTools(ToolCallingChatOptions options) {
        if (options == null) options = ToolCallingChatOptions.builder().build();
        ReactAgent.requireDeclaredProviderTools(options);
        Map<String, ToolCallback> declaredToolsByName = new LinkedHashMap<>();
        tools.forEach(tool -> declaredToolsByName.put(tool.getToolDefinition().name(), tool));
        List<ToolCallback> candidates = options.getToolCallbacks() == null ? List.of() : options.getToolCallbacks();
        List<ToolCallback> selected = candidates.stream().map(tool -> tool.getToolDefinition().name())
                .distinct().filter(declaredToolsByName::containsKey).map(declaredToolsByName::get).toList();
        Map<String, Object> context = new LinkedHashMap<>(toolContext);
        if (options.getToolContext() != null) context.putAll(options.getToolContext());
        context.put(AgentRunContext.AGENT_NAME, agent.agentName);
        context.put(AgentRunContext.SESSION_ID, sessionId);
        return options.mutate().toolCallbacks(selected).toolContext(context).build();
    }

    private ToolCallLifecycle lifecycle(ToolBatchOrigin location) {
        List<ToolCallLifecycleListener> listeners = new ArrayList<>(agent.toolCallListeners);
        listeners.add(AgentRunSupport.sseToolListener(eventConsumer));
        return new ToolCallLifecycle(listeners, agent.toolExecutionExceptionProcessor,
                (receipt, duration) -> appendTool(location.originAssistantMessageSequence(), located(receipt, location), duration));
    }

    private record ToolBatchOrigin(String originRunId, int originAssistantMessageSequence) {}

    private record ReactLoopOutcome(AssistantMessage assistantMessage, ToolBatchOutcome.WorkflowHandoff workflowHandoff, int assistantMessageSequence, List<ToolResultPart> uncommittedReceipts) {
        ReactLoopOutcome(AssistantMessage reply) { this(reply, null, 0, List.of()); }
    }

    private ReactLoopOutcome iterate(AgentState state) {
        while (modelIteration < agent.maxModelIterations) {
            AgentRunContext iterationContext = baseContext.withModelIteration(modelIteration + 1);
            ToolCallingChatOptions options = options();
            runHooks(agent.hooks, ModelHook.class, hook -> hook.beforeModel(state, options, iterationContext));
            AtomicReference<ModelRequest> responseSourceRequest = new AtomicReference<>();
            Prompt prompt = new Prompt(ConversationTranscript.copyMessages(state.messages()), options);
            ChatResponse response = callModel(prompt, responseSourceRequest);
            AssistantMessage reply = requireAssistant(response);
            agent.toolBatchExecutor.validateToolCalls(reply);
            state.appendMessage(reply);
            ToolCallingChatOptions effectiveOptions = responseSourceRequest.get().getOptions();
            AgentRunContext completedContext = baseContext.withModelIteration(modelIteration);
            runHooks(agent.afterHooks, ModelHook.class, hook -> hook.afterModel(state, completedContext));
            // Hook 可以替换助手消息；以最终消息和实际采用的模型请求重新校验整批。
            reply = latestAssistant(state);
            agent.toolBatchExecutor.validateToolCalls(reply);
            // 所有工具名必须在实际提供的列表中，否则在运行任何工具回调和写入工具回执前停止。
            requireAvailableTools(reply.getToolCalls(), effectiveOptions.getToolCallbacks());
            if (!reply.hasToolCalls()) {
                runHooks(agent.afterHooks, AgentHook.class, hook -> hook.afterAgent(state, completedContext));
                return new ReactLoopOutcome(latestAssistant(state));
            }
            // 先保留调用方消息，后续每条回执按该消息序号与原调用 ID 配对。
            int messageSequence = appendAssistant(reply);
            AgentRunSupport.publish(eventConsumer, AgentEventType.MODEL_COMPLETED, sessionId, modelIteration, reply.getText(), null, null);
            ReactLoopOutcome paused = executeBatch(state, reply, effectiveOptions, new ArrayList<>(), new ToolBatchOrigin(runId, messageSequence), null);
            if (paused != null) return paused;
        }
        return null;
    }

    private ReactLoopOutcome executeBatch(AgentState state, AssistantMessage toolCallMessage, ToolCallingChatOptions options,
            List<ToolResultPart> completedReceipts, ToolBatchOrigin location, String receivedAt) {
        List<AssistantMessage.ToolCall> calls = toolCallMessage.getToolCalls();
        // 初次执行前序为空；恢复时前序已包含用户答复，所以这里只执行后缀。
        List<AssistantMessage.ToolCall> remainingToolCalls = calls.subList(completedReceipts.size(), calls.size());
        Map<String, ToolCallback> availableToolsByName = new LinkedHashMap<>();
        for (ToolCallback tool : options.getToolCallbacks()) {
            availableToolsByName.put(tool.getToolDefinition().name(), tool);
        }
        Map<String, Object> mergedContext = new LinkedHashMap<>(toolContext);
        if (options.getToolContext() != null) {
            mergedContext.putAll(options.getToolContext());
        }
        AgentRunContext batchContext = new AgentRunContext(
                sessionId, runId, agent.agentName, modelIteration, location.originAssistantMessageSequence(), mergedContext);
        ToolBatchOutcome outcome = agent.toolBatchExecutor.executeBatch(
                remainingToolCalls, availableToolsByName, agent.toolInterceptors, batchContext, state, lifecycle(location));
        if (outcome instanceof ToolBatchOutcome.Completed completed) {
            completedReceipts.addAll(completed.completedReceipts());
            insertReceipts(state, toolCallMessage, ToolResponseMessage.builder().results(completedReceipts)
                    .metadata(receivedAt == null ? Map.of() : Map.of("receivedAt", receivedAt)).build());
            return null;
        }
        if (outcome instanceof ToolBatchOutcome.AwaitingUserInput needUserInput) {
            completedReceipts.addAll(needUserInput.completedReceipts());
            return pause(state, toolCallMessage, options, completedReceipts, needUserInput.pendingQuestion(), location);
        }
        ToolBatchOutcome.WorkflowHandoff startWorkflow = (ToolBatchOutcome.WorkflowHandoff) outcome;
        completedReceipts.addAll(startWorkflow.completedReceipts());
        // 这些是待提交的启动与未执行回执，由工作流绑定时一起写入。
        List<ToolResultPart> uncommittedReceipts = new ArrayList<>();
        uncommittedReceipts.add(ConversationTranscript.toolResult(startWorkflow.call(), "工作流已启动"));
        for (AssistantMessage.ToolCall call : calls.subList(completedReceipts.size() + 1, calls.size())) {
            uncommittedReceipts.add(new ToolResultPart(call.id(), call.name(), List.of(TextPart.of("工作流已接管，本次未执行")),
                    false, null, Map.of(ConversationTranscript.TOOL_SKIPPED, "true")));
        }
        // 补齐原批次的模型消息，但不会把未执行的调用当成真正完成。
        completedReceipts.addAll(uncommittedReceipts);
        insertReceipts(state, toolCallMessage, ToolResponseMessage.builder().results(completedReceipts).build());
        return new ReactLoopOutcome(toolCallMessage, startWorkflow, location.originAssistantMessageSequence(),
                uncommittedReceipts.stream().map(receipt -> located(receipt, location)).toList());
    }

    private ReactLoopOutcome pause(AgentState state, AssistantMessage toolCallMessage, ToolCallingChatOptions options,
            List<ToolResultPart> completedReceipts, PendingQuestion question, ToolBatchOrigin location) {
        // 断点只保存恢复所需的前序回执、工具名称和原调用位置，不保存原 Run 的 ToolContext。
        List<String> allowedToolNames = options.getToolCallbacks().stream().map(tool -> tool.getToolDefinition().name()).toList();
        state.setPendingToolBatch(new PendingToolBatch(question, completedReceipts, allowedToolNames, location.originRunId(), location.originAssistantMessageSequence()));
        List<Message> suspendedMessages = state.messages();
        // 普通聊天对外展示问题文本；内部则保留原调用批次供回复后恢复。
        AssistantMessage visibleAssistantMessage = toolCallMessage;
        if (!workflowNodeExecution) {
            List<Message> displayMessages = new ArrayList<>(state.messages());
            String questionText = toolCallMessage.getText().isBlank() ? question.questionText() : toolCallMessage.getText() + "\n" + question.questionText();
            displayMessages.set(displayMessages.lastIndexOf(toolCallMessage), new AssistantMessage(questionText));
            state.replaceMessages(displayMessages);
            runHooks(agent.afterHooks, AgentHook.class, hook -> hook.afterAgent(state, baseContext.withModelIteration(modelIteration)));
            visibleAssistantMessage = latestAssistant(state);
        }
        // 把内部等待快照放回工作状态，不能用展示文本代替待恢复的调用。
        state.replaceMessages(suspendedMessages);
        return new ReactLoopOutcome(visibleAssistantMessage);
    }

    private ToolResultPart located(ToolResultPart receipt, ToolBatchOrigin location) {
        // 只有跨 Run 的回执需要显式标记来源，本 Run 回执沿用原有配对方式。
        if (runId.equals(location.originRunId())) return receipt;
        Map<String, String> attributes = new LinkedHashMap<>(receipt.attributes());
        attributes.put(ConversationTranscript.TOOL_ORIGIN_RUN, location.originRunId());
        return receipt.withAttributes(attributes);
    }

    private void insertReceipts(AgentState state, AssistantMessage toolCallMessage, ToolResponseMessage receipts) {
        List<Message> updated = new ArrayList<>(state.messages());
        // 完整工具响应紧跟原调用消息，不能将未完成批次提交给模型。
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
        AgentRunSupport.publish(eventConsumer, AgentEventType.COMPLETED, sessionId, modelIteration, null, null,
                AgentTerminalStatus.ITERATION_LIMIT);
    }

    private ChatResponse callModel(Prompt prompt, AtomicReference<ModelRequest> responseSourceRequest) {
        AgentRunContext callContext = baseContext.withModelIteration(++modelIteration);
        if (workflowNodeExecution) runModelIteration.incrementAndGet();
        ModelRequest request = ModelRequest.fromPrompt(prompt, callContext);
        responseSourceRequest.set(request);
        Map<String, ModelRequest> subscribedRequestsById = new ConcurrentHashMap<>();
        AtomicReference<ModelRequest> acceptedResponseRequest = new AtomicReference<>();
        AgentRunSupport.publish(eventConsumer, AgentEventType.MODEL_STARTED, sessionId, modelIteration, null, null, null);
        ModelCallHandler handler = InterceptorChain.chainModelInterceptors(agent.modelInterceptors, intercepted -> {
            ModelRequest effectiveRequest = ModelRequest.builder(intercepted)
                    .options(limitTools(intercepted.getOptions())).build();
            String requestId = UUID.randomUUID().toString();
            // 只登记真正订阅的模型请求，未采用的备选请求不决定工具权限。
            Flux<ChatResponse> source = Flux.defer(() -> {
                subscribedRequestsById.put(requestId, effectiveRequest);
                return agent.chatModel.stream(ConversationSummarySupport.forInference(effectiveRequest.toPrompt()));
            });
            return source.map(chunk ->
                    ChatResponse.builder().from(chunk).metadata(MODEL_REQUEST_ID, requestId).build());
        });
        return streamModel(handler.call(request), chunk -> {
            String requestId = chunk.getMetadata().get(MODEL_REQUEST_ID);
            ModelRequest selected;
            if (requestId != null) {
                selected = subscribedRequestsById.get(requestId);
                Assert.state(selected != null, "模型响应没有对应的请求");
            } else {
                Assert.state(subscribedRequestsById.size() <= 1, "多路模型响应必须保留原响应 metadata，以确定工具范围");
                selected = subscribedRequestsById.isEmpty() ? request : subscribedRequestsById.values().iterator().next();
            }
            // 同一次输出不能混入工具范围或上下文不同的模型请求。
            ModelRequest previous = acceptedResponseRequest.getAndSet(selected);
            Assert.state(previous == null || previous.getOptions().equals(selected.getOptions()),
                    "不能合并工具范围或上下文不同的模型响应");
            responseSourceRequest.set(selected);
        });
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
            // DB 失联时不能假报成功；未提交的 Run 由后续冷启动标记中断。
            AgentRunSupport.logFailure(failure);
        }
    }

    private ChatResponse streamModel(Flux<ChatResponse> source, Consumer<ChatResponse> acceptRequest) {
        AtomicReference<ChatResponse> aggregatedResponse = new AtomicReference<>();
        // 先确定响应的请求来源，再区分可见正文和供应商的思考输出。
        Flux<ChatResponse> visibleAssistantMessage = source.doOnNext(acceptRequest).map(this::separateLegacyReasoning);
        Flux<ChatResponse> chunks = visibleAssistantMessage.doOnNext(chunk -> {
            if (chunk.getResult() == null) {
                return;
            }
            AssistantMessage output = chunk.getResult().getOutput();
            if (Boolean.TRUE.equals(output.getMetadata().get("isThought"))) {
                return;
            }
            for (MessagePart part : output.getParts()) {
                if (part instanceof TextPart text && !text.text().isEmpty()
                        && (StreamingParts.partIndex(part) == null || StreamingParts.isPartial(part))) {
                    publishText(text.text());
                }
            }
        });
        // 正文可以先发，工具执行要等模型流聚合出完整调用。
        new MessageAggregator().aggregate(chunks, aggregatedResponse::set).blockLast(Duration.ofMinutes(2));
        return aggregatedResponse.get();
    }

    private void publishText(String text) {
        if (text.isEmpty()) return;
        pendingAssistantText.append(text);
        AgentRunSupport.publish(eventConsumer, AgentEventType.TEXT_DELTA, sessionId, modelIteration, text, null, null);
    }

    private ChatResponse separateLegacyReasoning(ChatResponse response) {
        if (response.getResult() == null) {
            return response;
        }
        Generation generation = response.getResult();
        AssistantMessage output = generation.getOutput();
        if (!Boolean.parseBoolean(String.valueOf(output.getMetadata().get("isThought")))) {
            return response;
        }
        // 在聚合前转为独立推理部分，避免隐藏文本在完成事件中重新成为公开正文。
        List<MessagePart> parts = new ArrayList<>(output.getParts().size());
        for (MessagePart part : output.getParts()) {
            parts.add(part instanceof TextPart text
                    ? new ReasoningPart(text.text(), null, text.payload(), text.attributes()) : part);
        }
        Map<String, Object> metadata = new LinkedHashMap<>(output.getMetadata());
        metadata.remove("isThought");
        AssistantMessage assistant = AssistantMessage.builder().parts(parts).properties(metadata).build();
        return new ChatResponse(List.of(new Generation(assistant, generation.getMetadata())), response.getMetadata());
    }

    private AssistantMessage requireAssistant(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            throw new IllegalStateException("模型未返回有效消息");
        }
        FinishReasonCategory category = response.getResult().getMetadata().getFinishReasonCategory();
        if (category == FinishReasonCategory.TRUNCATED || category == FinishReasonCategory.FILTERED) {
            throw new IllegalStateException("模型输出被截断或过滤，不能作为完整回答或工具请求：" + category);
        }
        AssistantMessage assistant = response.getResult().getOutput();
        if (!assistant.hasToolCalls() && !StringUtils.hasText(assistant.getText())) {
            throw new IllegalStateException("模型既未返回最终文本，也未请求工具调用");
        }
        return assistant;
    }

    private int appendAssistant(AssistantMessage message) {
        int assistantMessageSequence = nextMessageSequence.get();
        agent.conversationStore.appendAssistant(identity, runId, assistantMessageSequence,
                workflowNodeExecution ? runModelIteration.get() : modelIteration, message);
        nextMessageSequence.incrementAndGet();
        pendingAssistantText.setLength(0);
        return assistantMessageSequence;
    }

    private void appendTool(int assistantMessageSequence, ToolResultPart receipt, long durationMs) {
        // 执行线程被中断时仍保留已经返回的工具回执。
        boolean interrupted = Thread.interrupted();
        try {
            agent.conversationStore.appendToolResult(identity, runId, nextMessageSequence.get(),
                    workflowNodeExecution ? runModelIteration.get() : modelIteration, assistantMessageSequence, receipt, durationMs);
            nextMessageSequence.incrementAndGet();
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private void finishIncomplete(ConversationRunStatus status, String note) {
        boolean interrupted = Thread.interrupted();
        try {
            AssistantMessage partialMessage = pendingAssistantText.isEmpty()
                    ? null : new AssistantMessage(pendingAssistantText.toString());
            agent.conversationStore.finishIncomplete(identity, runId, status, note, nextMessageSequence.get(), modelIteration, partialMessage);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
