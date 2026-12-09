package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.*;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.model.workflow.WorkflowSnapshot.*;
import com.dataagent.runtime.agent.OverAllState.ReplaceAllWith;
import com.dataagent.runtime.helper.AgentRunHelper;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.helper.SummarizationHelper;
import com.dataagent.runtime.hook.AgentHook;
import com.dataagent.runtime.hook.Hook;
import com.dataagent.runtime.hook.ModelHook;
import com.dataagent.runtime.interceptor.InterceptorChain;
import com.dataagent.runtime.toolexecutor.AskUserResponse;
import com.dataagent.runtime.toolexecutor.ToolCallExecutionContext;
import com.dataagent.runtime.toolexecutor.ToolCallLifecycle;
import com.dataagent.runtime.toolexecutor.ToolCallLifecycleListener;
import com.dataagent.runtime.workflow.NodeContext.ReactResult;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.chat.UserInputRequired;
import com.dataagent.tool.workflow.StartWorkflowTool;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.messages.part.*;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 已受理 Run 的一次 ReAct 执行，聊天与图内访问共用模型、Hook 和工具批次语义。 */
final class ReactLoop {
    private static final String RUN_FAILED = "本轮未完成，请检查模型或对话存储后重试。";
    private static final String ALLOWED_TOOL_NAMES = "runtime.allowedToolNames";
    private static final String MODEL_REQUEST_ID = "runtime.modelRequestId";
    private final ReactAgent agent;
    private final AccountIdentity identity;
    private final String sessionId;
    private final String runId;
    private final Map<String, Object> toolContext;
    private final Consumer<AgentEvent> events;
    private final String name;
    private final boolean nodeExecution;
    private final RunnableConfig config;
    private int modelIteration;
    private int nextMessageSequence = 1;
    private final StringBuffer pendingAssistantText = new StringBuffer();

    ReactLoop(ReactAgent agent, AccountIdentity identity, String sessionId, String runId, Map<String, Object> toolContext,
            Consumer<AgentEvent> events, String name, boolean nodeExecution) {
        this.agent = agent;
        this.identity = identity;
        this.sessionId = sessionId;
        this.runId = runId;
        this.toolContext = toolContext;
        this.events = !nodeExecution ? events : event -> {
            if (event.getType() == AgentEventTypeEnum.TOOL_STARTED || event.getType() == AgentEventTypeEnum.TOOL_COMPLETED) {
                events.accept(event);
            }
        };
        this.name = name;
        this.nodeExecution = nodeExecution;
        this.config = new RunnableConfig(sessionId, Map.of(ToolCallRequestContext.RUN_ID, runId,
                RunnableConfig.AGENT_NAME_KEY, name, ToolCallRequestContext.SESSION_ID, sessionId));
    }

    void chat(String input, QuestionReply feedback, RunStartContext start, Instant receivedAt, Map<String, ReactAgent.RegisteredWorkflow> workflows) {
        try {
            OverAllState state = new OverAllState(start.getState());
            if (!start.isCheckpointRestored() && StringUtils.hasText(agent.systemPrompt)) {
                state.updateState(Map.of(Hook.MESSAGES, new SystemMessage(agent.systemPrompt)));
            }
            if (state.pendingQuestion() == null) state.updateState(Map.of(Hook.MESSAGES, new UserMessage(input)));
            AgentRunHelper.publish(events, AgentEventTypeEnum.STARTED, sessionId, 0, null, null, null);
            runHooks(agent.hooks, AgentHook.class, state, hook -> hook.beforeAgent(state, config));
            if (state.pendingQuestion() != null) {
                resume(state, start.getState().system().messages(), state.pendingQuestion(), feedback, input, receivedAt.toString());
            }
            StartWorkflowTool startWorkflow = agent.tools.stream().filter(StartWorkflowTool.class::isInstance)
                    .map(StartWorkflowTool.class::cast).findFirst().orElse(null);
            Outcome outcome = iterate(state, startWorkflow);
            if (outcome == null) {
                finishAtIterationLimit();
            } else if (outcome.workflowStartCall() != null) {
                List<Message> messagesBeforeWorkflowStart = new ArrayList<>(state.messages());
                messagesBeforeWorkflowStart.remove(messagesBeforeWorkflowStart.lastIndexOf(outcome.reply()));
                state.updateState(Map.of(Hook.MESSAGES, new ReplaceAllWith(messagesBeforeWorkflowStart)));
                StartWorkflowTool.Selection selection = startWorkflow.parse(outcome.workflowStartCall().arguments());
                ReactAgent.RegisteredWorkflow workflow = workflows.get(selection.workflow());
                Assert.state(workflow != null, "请选择当前运行已注册的工作流");
                workflow.starter().start(selection.request(), events, nextMessageSequence, modelIteration, state.checkpoint());
            } else {
                AssistantMessage reply = outcome.reply();
                agent.saver.finishCompleted(identity, runId, nextMessageSequence, modelIteration, state.checkpoint(), reply);
                AgentRunHelper.publish(events, AgentEventTypeEnum.MODEL_COMPLETED, sessionId, modelIteration, reply.getText(), null, null);
                events.accept(new AgentEvent(AgentEventTypeEnum.COMPLETED, sessionId, modelIteration, reply.getText(), null,
                        AgentTerminalStatus.COMPLETED, state.pendingQuestion()));
            }
        } catch (RuntimeException failure) {
            AgentRunHelper.logFailure(failure);
            String note = failure instanceof ToolScopeChangedException ? failure.getMessage() : RUN_FAILED;
            finishAbnormally(ConversationRunStatus.FAILED, note);
            AgentRunHelper.publish(events, AgentEventTypeEnum.ERROR, sessionId, modelIteration, note, null, AgentTerminalStatus.FAILED);
        }
    }

    ReactResult run(ReactFrame frame, Pending pending, Answer answer, String input, String instructions) {
        modelIteration = frame.iterations();
        OverAllState state = new OverAllState(frame.messages());
        if (frame.messages().isEmpty()) {
            state.updateState(Map.of(Hook.MESSAGES, List.of(new SystemMessage(instructions), new UserMessage(input))));
            runHooks(agent.hooks, AgentHook.class, state, hook -> hook.beforeAgent(state, config));
        }
        if (pending != null) {
            resume(state, frame.messages(), pending.question(), answer.feedback(), answer.text(), answer.receivedAt());
        }
        Outcome outcome = iterate(state, null);
        if (outcome == null) throw new ReactIterationLimitException(modelIteration);
        if (state.pendingQuestion() == null) return new ReactResult(outcome.reply().getText(), null, null);
        return new ReactResult(null, new ReactFrame(frame.visitId(), name, state.messages(), modelIteration), state.pendingQuestion());
    }

    private void resume(OverAllState state, List<Message> history, PendingQuestion question, QuestionReply feedback,
            String text, String receivedAt) {
        List<Message> messages = AskUserResponse.resume(history, question, feedback, text, receivedAt,
                calls -> executeResumedTools(state, resumedOptions(history, calls), calls));
        state.setPendingQuestion(null);
        state.updateState(Map.of(Hook.MESSAGES, new ReplaceAllWith(messages)));
    }

    private ToolCallingChatOptions resumedOptions(List<Message> history, List<AssistantMessage.ToolCall> calls) {
        Object scope = history.get(history.size() - 1).getMetadata().get(ALLOWED_TOOL_NAMES);
        if (!(scope instanceof List<?> names) || names.stream().anyMatch(name -> !(name instanceof String))) {
            throw new ToolScopeChangedException("待答批次缺少有效的原始工具范围");
        }
        ToolCallingChatOptions options = options();
        List<ToolCallback> available = options.getToolCallbacks().stream()
                .filter(tool -> names.contains(tool.getToolDefinition().name())).toList();
        for (AssistantMessage.ToolCall call : calls) {
            if (available.stream().noneMatch(tool -> tool.getToolDefinition().name().equals(call.name()))) {
                throw new ToolScopeChangedException("待答批次的工具范围已变化：" + call.name());
            }
        }
        return options.mutate().toolCallbacks(available).build();
    }

    private ToolCallingChatOptions options() {
        ToolCallingChatOptions defaults = ModelRequest.fromPrompt(new Prompt(List.of(), agent.model.getOptions()), Map.of()).getOptions();
        ToolCallingChatOptions.Builder<?> builder = defaults == null ? ToolCallingChatOptions.builder() : defaults.mutate();
        return builder.toolCallbacks(agent.tools)
                .toolContext(toolContext).toolContext("agentName", name)
                .toolContext(ToolCallRequestContext.SESSION_ID, sessionId).build();
    }

    /** 拦截器仅选择声明过的名称，定义和实现始终来自 Agent。 */
    private ToolCallingChatOptions limitTools(ToolCallingChatOptions options) {
        if (options == null) options = ToolCallingChatOptions.builder().build();
        ReactAgent.requireDeclaredProviderTools(options);
        Map<String, ToolCallback> declared = new LinkedHashMap<>();
        agent.tools.forEach(tool -> declared.put(tool.getToolDefinition().name(), tool));
        List<ToolCallback> candidates = options.getToolCallbacks() == null ? List.of() : options.getToolCallbacks();
        List<ToolCallback> selected = candidates.stream().map(tool -> tool.getToolDefinition().name())
                .distinct().filter(declared::containsKey).map(declared::get).toList();
        Map<String, Object> context = new LinkedHashMap<>(toolContext);
        if (options.getToolContext() != null) context.putAll(options.getToolContext());
        context.put("agentName", name);
        context.put(ToolCallRequestContext.SESSION_ID, sessionId);
        return options.mutate().toolCallbacks(selected).toolContext(context).build();
    }

    private Prompt executionPrompt(List<Message> messages, ToolCallingChatOptions options, int sequence) {
        return new Prompt(messages, options.mutate()
                .toolContext(ToolCallRequestContext.SESSION_ID, sessionId)
                .toolContext(ToolCallRequestContext.RUN_ID, runId)
                .toolContext(ToolCallRequestContext.MODEL_ITERATION, modelIteration)
                .toolContext(ToolCallRequestContext.ASSISTANT_MESSAGE_SEQUENCE, sequence).build());
    }

    private ToolCallLifecycle lifecycle(int sequence) {
        List<ToolCallLifecycleListener> listeners = new ArrayList<>(agent.toolCallListeners);
        listeners.add(AgentRunHelper.sseToolListener(events));
        return new ToolCallLifecycle(listeners, agent.toolExecutionExceptionProcessor,
                (receipt, duration) -> appendTool(sequence, receipt, duration));
    }

    private record Outcome(AssistantMessage reply, AssistantMessage.ToolCall workflowStartCall) {}

    private Outcome iterate(OverAllState state, StartWorkflowTool startWorkflow) {
        while (modelIteration < agent.maxIterations) {
            state.setModelIteration(modelIteration + 1);
            ToolCallingChatOptions options = options();
            config.context().put(Hook.MODEL_OPTIONS, options);
            runHooks(agent.hooks, ModelHook.class, state, hook -> hook.beforeModel(state, config));
            Map<String, Object> requestContext = state.modelContext();
            requestContext.putAll(config.metadata().orElseGet(Map::of));
            AtomicReference<ModelRequest> executedRequest = new AtomicReference<>();
            Prompt prompt = new Prompt(ConversationTranscript.copyMessages(state.messages()), options);
            ChatResponse response = callModel(prompt, requestContext, executedRequest);
            AssistantMessage reply = requireAssistant(response);
            agent.agentToolCallingManager.validateToolCalls(reply);
            state.setModelIteration(modelIteration);
            state.updateState(Map.of(Hook.MESSAGES, reply));
            runHooks(agent.afterHooks, ModelHook.class, state, hook -> hook.afterModel(state, config));
            reply = latestAssistant(state);
            agent.agentToolCallingManager.validateToolCalls(reply);
            ModelRequest request = executedRequest.get();
            requireAvailableTools(reply.getToolCalls(), request.getOptions().getToolCallbacks());
            if (startWorkflow != null && reply.getToolCalls().stream().anyMatch(call -> StartWorkflowTool.NAME.equals(call.name()))) {
                if (reply.getToolCalls().size() == 1) {
                    requireAvailableTools(reply.getToolCalls(), request.getOptions().getToolCallbacks());
                    return new Outcome(reply, reply.getToolCalls().get(0));
                }
                rejectMixedWorkflowStartCalls(state, reply);
                continue;
            }
            PendingQuestion pending = askChatQuestion(reply, request, state);
            if (pending != null) {
                List<Message> waiting = new ArrayList<>(prompt.getInstructions());
                Map<String, Object> metadata = new LinkedHashMap<>(reply.getMetadata());
                metadata.put(ALLOWED_TOOL_NAMES, request.getOptions().getToolCallbacks().stream()
                        .map(tool -> tool.getToolDefinition().name()).toList());
                waiting.add(AssistantMessage.builder().parts(reply.getParts()).properties(metadata).build());
                if (!nodeExecution) {
                    String visible = reply.getText().isBlank() ? pending.question() : reply.getText() + "\n" + pending.question();
                    List<Message> visibleMessages = new ArrayList<>(state.messages());
                    visibleMessages.set(visibleMessages.lastIndexOf(reply), new AssistantMessage(visible));
                    state.updateState(Map.of(Hook.MESSAGES, new ReplaceAllWith(visibleMessages)));
                    runHooks(agent.afterHooks, AgentHook.class, state, hook -> hook.afterAgent(state, config));
                    reply = latestAssistant(state);
                }
                state.updateState(Map.of(Hook.MESSAGES, new ReplaceAllWith(waiting)));
                return new Outcome(reply, null);
            }
            if (!reply.hasToolCalls()) {
                runHooks(agent.afterHooks, AgentHook.class, state, hook -> hook.afterAgent(state, config));
                return new Outcome(latestAssistant(state), null);
            }
            int sequence = appendAssistant(reply);
            AgentRunHelper.publish(events, AgentEventTypeEnum.MODEL_COMPLETED, sessionId, modelIteration, reply.getText(), null, null);
            Prompt execution = executionPrompt(prompt.getInstructions(), request.getOptions(), sequence);
            ChatResponse effective = new ChatResponse(List.of(new Generation(reply, response.getResult().getMetadata())), response.getMetadata());
            List<Message> history = agent.agentToolCallingManager.executeToolCalls(execution, effective, agent.toolInterceptors,
                    new ToolCallExecutionContext(config, state), lifecycle(sequence)).conversationHistory();
            insertReceipts(state, reply, (ToolResponseMessage) history.get(history.size() - 1));
        }
        return null;
    }

    private void rejectMixedWorkflowStartCalls(OverAllState state, AssistantMessage batch) {
        List<ToolResultPart> results = batch.getToolCalls().stream().map(call -> ToolResultPart.of(
                new ToolResponseMessage.ToolResponse(call.id(), call.name(), "本批次未执行。请单独调用工作流启动工具，或重新选择其他工具。"))).toList();
        int sequence = appendAssistant(batch);
        results.forEach(result -> appendTool(sequence, result, 0));
        insertReceipts(state, batch, ToolResponseMessage.builder().results(results).build());
    }

    private void insertReceipts(OverAllState state, AssistantMessage batch, ToolResponseMessage receipts) {
        List<Message> updated = new ArrayList<>(state.messages());
        updated.add(updated.lastIndexOf(batch) + 1, receipts);
        state.updateState(Map.of(Hook.MESSAGES, new ReplaceAllWith(updated)));
    }

    private PendingQuestion askChatQuestion(AssistantMessage batch, ModelRequest request, OverAllState state) {
        List<AssistantMessage.ToolCall> asks = batch.getToolCalls().stream().filter(c -> AskUserTool.NAME.equals(c.name())).toList();
        if (asks.isEmpty()) return null;
        Assert.isTrue(asks.size() == 1, "每个批次只能有一个待答问题");
        AssistantMessage.ToolCall ask = asks.get(0);
        requireAvailableTools(batch.getToolCalls(), request.getOptions().getToolCallbacks());
        UserInputRequired signal = agent.agentToolCallingManager.invokeAskUser(request.toPrompt(), ask, agent.toolInterceptors,
                new ToolCallExecutionContext(config, state));
        PendingQuestion pending = new PendingQuestion(UUID.randomUUID().toString(), ask.id(), signal.question(), signal.options());
        state.setPendingQuestion(pending);
        return pending;
    }

    private static void requireAvailableTools(List<AssistantMessage.ToolCall> calls, List<ToolCallback> available) {
        for (AssistantMessage.ToolCall call : calls) {
            Assert.isTrue(available.stream().anyMatch(t -> t.getToolDefinition().name().equals(call.name())),
                    () -> "工具批次包含未提供的工具：" + call.name());
        }
    }

    private void finishAtIterationLimit() {
        finishIncomplete(ConversationRunStatus.ITERATION_LIMIT, ReactIterationLimitException.NOTE);
        AgentRunHelper.publish(events, AgentEventTypeEnum.COMPLETED, sessionId, modelIteration, null, null,
                AgentTerminalStatus.ITERATION_LIMIT);
    }

    private List<ToolResultPart> executeResumedTools(OverAllState state, ToolCallingChatOptions options,
            List<AssistantMessage.ToolCall> calls) {
        requireAvailableTools(calls, options.getToolCallbacks());
        AssistantMessage tools = AssistantMessage.builder().toolCalls(calls).build();
        agent.agentToolCallingManager.validateToolCalls(tools);
        int sequence = appendAssistant(tools);
        Prompt execution = executionPrompt(state.messages(), options, sequence);
        List<Message> executed = agent.agentToolCallingManager.executeToolCalls(execution,
                new ChatResponse(List.of(new Generation(tools))), agent.toolInterceptors, new ToolCallExecutionContext(config, state), lifecycle(sequence)).conversationHistory();
        return ((ToolResponseMessage) executed.get(executed.size() - 1)).getResults();
    }

    private ChatResponse callModel(Prompt prompt, Map<String, Object> context, AtomicReference<ModelRequest> executedRequest) {
        context.put(ToolCallRequestContext.MODEL_ITERATION, ++modelIteration);
        ModelRequest request = ModelRequest.fromPrompt(prompt, context);
        executedRequest.set(request);
        Map<String, ModelRequest> subscribed = new ConcurrentHashMap<>();
        AtomicReference<ModelRequest> accepted = new AtomicReference<>();
        AgentRunHelper.publish(events, AgentEventTypeEnum.MODEL_STARTED, sessionId, modelIteration, null, null, null);
        ModelCallHandler handler = InterceptorChain.chainModelInterceptors(agent.modelInterceptors, intercepted -> {
            ModelRequest effective = ModelRequest.builder(intercepted)
                    .options(limitTools(intercepted.getOptions())).build();
            String requestId = UUID.randomUUID().toString();
            Flux<ChatResponse> source = Flux.defer(() -> {
                subscribed.put(requestId, effective);
                return agent.model.stream(SummarizationHelper.forInference(effective.toPrompt()));
            });
            return ModelResponse.of(InterceptorChain.applyStreamingInterceptors(agent.streamingInterceptors, source, effective)
                    .map(chunk -> ChatResponse.builder().from(chunk).metadata(MODEL_REQUEST_ID, requestId).build()));
        });
        return streamModel(handler.call(request), chunk -> {
            String requestId = chunk.getMetadata().get(MODEL_REQUEST_ID);
            ModelRequest selected;
            if (requestId != null) {
                selected = subscribed.get(requestId);
                Assert.state(selected != null, "模型响应没有对应的请求");
            } else {
                Assert.state(subscribed.size() <= 1, "多路模型响应必须保留原响应 metadata，以确定工具范围");
                selected = subscribed.isEmpty() ? request : subscribed.values().iterator().next();
            }
            ModelRequest previous = accepted.getAndSet(selected);
            Assert.state(previous == null || previous.getOptions().equals(selected.getOptions()),
                    "不能合并工具范围或上下文不同的模型响应");
            executedRequest.set(selected);
        });
    }

    private <T extends Hook> void runHooks(List<Hook> orderedHooks, Class<T> hookType, OverAllState state,
            Function<T, CompletableFuture<Map<String, Object>>> callback) {
        for (Hook hook : orderedHooks) {
            if (hookType.isInstance(hook)) {
                state.updateState(Mono.fromFuture(callback.apply(hookType.cast(hook))).block());
            }
        }
    }

    private AssistantMessage latestAssistant(OverAllState state) {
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
            AgentRunHelper.logFailure(failure);
        }
    }

    private ChatResponse streamModel(ModelResponse modelResponse, Consumer<ChatResponse> acceptRequest) {
        AtomicReference<ChatResponse> response = new AtomicReference<>();
        Flux<ChatResponse> source;
        if (modelResponse.getMessage() instanceof AssistantMessage assistant) {
            ChatResponse original = modelResponse.getChatResponse();
            source = Flux.just(original == null ? new ChatResponse(List.of(new Generation(assistant)))
                    : new ChatResponse(List.of(new Generation(assistant, original.getResult().getMetadata())), original.getMetadata()));
        } else {
            @SuppressWarnings("unchecked")
            Flux<ChatResponse> stream = (Flux<ChatResponse>) modelResponse.getMessage();
            source = stream;
        }
        Flux<ChatResponse> visible = source.doOnNext(acceptRequest).map(this::separateLegacyReasoning);
        if (!agent.streamingOutputFilters.isEmpty()) visible = filterCompleteReply(visible);
        Flux<ChatResponse> chunks = visible.doOnNext(chunk -> {
            if (chunk.getResult() == null) {
                return;
            }
            AssistantMessage output = chunk.getResult().getOutput();
            if (Boolean.TRUE.equals(output.getMetadata().get("isThought"))) {
                return;
            }
            if (!agent.streamingOutputFilters.isEmpty()) {
                publishText(output.getText());
                return;
            }
            for (MessagePart part : output.getParts()) {
                if (part instanceof TextPart text && !text.text().isEmpty()
                        && (StreamingParts.partIndex(part) == null || StreamingParts.isPartial(part))) {
                    publishText(text.text());
                }
            }
        });
        new MessageAggregator().aggregate(chunks, response::set).blockLast(Duration.ofMinutes(2));
        return response.get();
    }

    private Flux<ChatResponse> filterCompleteReply(Flux<ChatResponse> source) {
        return Flux.defer(() -> {
            AtomicReference<ChatResponse> aggregated = new AtomicReference<>();
            return new MessageAggregator().aggregate(source, aggregated::set)
                    .then(Mono.fromSupplier(aggregated::get)).map(response -> {
                        Generation generation = response.getResult();
                        AssistantMessage output = generation.getOutput();
                        for (UnaryOperator<AssistantMessage> filter : agent.streamingOutputFilters) output = filter.apply(output);
                        return new ChatResponse(List.of(new Generation(output, generation.getMetadata())), response.getMetadata());
                    }).flux();
        });
    }

    private void publishText(String text) {
        if (text.isEmpty()) return;
        pendingAssistantText.append(text);
        AgentRunHelper.publish(events, AgentEventTypeEnum.TEXT_DELTA, sessionId, modelIteration, text, null, null);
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
        int assistantMessageSequence = nextMessageSequence;
        if (!nodeExecution) agent.saver.appendAssistant(identity, runId, nextMessageSequence, modelIteration, message);
        nextMessageSequence++;
        pendingAssistantText.setLength(0);
        return assistantMessageSequence;
    }

    private void appendTool(int assistantMessageSequence, ToolResultPart receipt, long durationMs) {
        if (nodeExecution) return;
        // 执行线程被中断时仍保留已经返回的工具回执。
        boolean interrupted = Thread.interrupted();
        try {
            agent.saver.appendToolResult(identity, runId, nextMessageSequence, modelIteration, assistantMessageSequence, receipt, durationMs);
            nextMessageSequence++;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private void finishIncomplete(ConversationRunStatus status, String note) {
        boolean interrupted = Thread.interrupted();
        try {
            AssistantMessage partialMessage = pendingAssistantText.isEmpty()
                    ? null : new AssistantMessage(pendingAssistantText.toString());
            agent.saver.finishIncomplete(identity, runId, status, note, nextMessageSequence, modelIteration, partialMessage);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

}
