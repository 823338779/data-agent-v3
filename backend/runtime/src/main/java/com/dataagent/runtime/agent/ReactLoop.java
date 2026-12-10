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
import com.dataagent.runtime.helper.ToolBatchProgress;
import static com.dataagent.runtime.helper.ToolBatchProgress.ALLOWED_TOOL_NAMES;
import com.dataagent.runtime.hook.AgentHook;
import com.dataagent.runtime.hook.Hook;
import com.dataagent.runtime.hook.ModelHook;
import com.dataagent.runtime.interceptor.InterceptorChain;
import com.dataagent.runtime.toolexecutor.AgentToolCallingManager.BatchControl;
import com.dataagent.runtime.toolexecutor.StaleQuestionReplyException;
import com.dataagent.runtime.toolexecutor.ToolCallExecutionContext;
import com.dataagent.runtime.toolexecutor.ToolCallLifecycle;
import com.dataagent.runtime.toolexecutor.ToolCallLifecycleListener;
import com.dataagent.runtime.workflow.NodeContext.ReactResult;
import com.dataagent.tool.chat.UserInputRequired;
import com.dataagent.tool.workflow.WorkflowStartRequested;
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
    private static final String MODEL_REQUEST_ID = "runtime.modelRequestId";
    private final ReactAgent agent;
    private final AccountIdentity identity;
    private final String sessionId;
    private final String runId;
    private final Map<String, Object> toolContext;
    private final Consumer<AgentEvent> events;
    private final boolean nodeExecution;
    private final List<ToolCallback> tools;
    private final RunnableConfig config;
    private int modelIteration;
    private int nextMessageSequence = 1;
    private final StringBuffer pendingAssistantText = new StringBuffer();

    ReactLoop(ReactAgent agent, AccountIdentity identity, String sessionId, String runId, Map<String, Object> toolContext,
            Consumer<AgentEvent> events, boolean nodeExecution, List<ToolCallback> tools) {
        this.agent = agent;
        this.identity = identity;
        this.sessionId = sessionId;
        this.runId = runId;
        this.toolContext = toolContext;
        // 工作流负责向外发布自己的正文和终态，节点只透出工具进度。
        this.events = !nodeExecution ? events : event -> {
            if (event.getType() == AgentEventTypeEnum.TOOL_STARTED || event.getType() == AgentEventTypeEnum.TOOL_COMPLETED) {
                events.accept(event);
            }
        };
        this.nodeExecution = nodeExecution;
        this.tools = tools;
        this.config = new RunnableConfig(sessionId, Map.of(ToolCallRequestContext.RUN_ID, runId,
                RunnableConfig.AGENT_NAME_KEY, agent.name, ToolCallRequestContext.SESSION_ID, sessionId));
    }

    void chat(String input, QuestionReply feedback, RunStartContext start, Instant receivedAt, Map<String, ReactAgent.WorkflowStarter> workflows) {
        try {
            OverAllState state = new OverAllState(start.getState());
            // 系统提示词只在会话没有恢复快照时初始化，续答沿用已存消息。
            if (!start.isCheckpointRestored() && StringUtils.hasText(agent.systemPrompt)) {
                state.updateState(Map.of(Hook.MESSAGES, new SystemMessage(agent.systemPrompt)));
            }
            // 澄清答复不是一条新的模型提问；恢复时它会作为原工具调用的回执。
            if (state.pendingQuestion() == null) state.updateState(Map.of(Hook.MESSAGES, new UserMessage(input)));
            AgentRunHelper.publish(events, AgentEventTypeEnum.STARTED, sessionId, 0, null, null, null);
            runHooks(agent.hooks, AgentHook.class, state, hook -> hook.beforeAgent(state, config));
            // 先处理已领取的待答批次，只有没有新暂停或接管时才进入模型循环。
            Outcome outcome = state.pendingQuestion() == null ? null
                    : resume(state, start.getState().system().messages(), state.pendingQuestion(), feedback, input, receivedAt.toString());
            if (outcome == null) outcome = iterate(state);
            if (outcome == null) {
                finishAtIterationLimit();
            } else if (outcome.workflow() != null) {
                // 顶层聊天把当前已受理 Run 交给工作流，不再走普通聊天的收尾分支。
                WorkflowStartRequested signal = outcome.workflow();
                ReactAgent.WorkflowStarter workflow = workflows.get(signal.selection().workflow());
                Assert.state(workflow != null, "请选择当前运行已注册的工作流");
                workflow.start(signal.selection().request(), events, nextMessageSequence, modelIteration, state.checkpoint(),
                        outcome.assistantSequence(), outcome.unwritten());
            } else {
                AssistantMessage reply = outcome.reply();
                // 先落库答复及快照，再发布终态；未提交的待答问题不能出现在前端。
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

    ReactResult run(ReactFrame frame, PendingQuestion pending, Answer answer, String input) {
        // 节点从当前访问的帧恢复模型轮次，用户回复不会重置迭代预算。
        modelIteration = frame.iterations();
        OverAllState state = new OverAllState(frame.messages());
        if (frame.messages().isEmpty()) {
            state.updateState(Map.of(Hook.MESSAGES, List.of(new SystemMessage(agent.systemPrompt), new UserMessage(input))));
            runHooks(agent.hooks, AgentHook.class, state, hook -> hook.beforeAgent(state, config));
        }
        Outcome outcome = pending == null ? null
                : resume(state, frame.messages(), pending, answer.feedback(), answer.text(), answer.receivedAt());
        if (outcome == null) outcome = iterate(state);
        if (outcome == null) throw new ReactIterationLimitException(modelIteration);
        if (state.pendingQuestion() == null) return new ReactResult(outcome.reply().getText(), null, null);
        // 把节点消息和轮次交给驱动器保存，不写成普通聊天的快照。
        return new ReactResult(null, new ReactFrame(frame.visitId(), agent.name, state.messages(), modelIteration), state.pendingQuestion());
    }

    private Outcome resume(OverAllState state, List<Message> history, PendingQuestion question, QuestionReply feedback,
            String text, String receivedAt) {
        if (!question.matches(feedback)) throw new StaleQuestionReplyException();
        Assert.hasText(text, "用户回答不能为空");
        // 暂存在快照末尾的是原工具批次，已完成前序结果记录在其内部元数据中。
        AssistantMessage saved = (AssistantMessage) history.get(history.size() - 1);
        question.verifyAgainst(saved);
        List<AssistantMessage.ToolCall> calls = saved.getToolCalls();
        ToolBatchProgress progress = ToolBatchProgress.read(saved);
        progress.requireQuestion(saved, question.toolCallId());
        List<ToolResultPart> prefix = new ArrayList<>(progress.receipts());
        // 前序回执的数量就是提问调用的位置；回答补上提问回执，不重跑前序工具。
        int questionIndex = prefix.size();
        List<AssistantMessage.ToolCall> remaining = calls.subList(questionIndex + 1, calls.size());
        // 先验证后续工具仍在允许范围，再写入本次问答回执或调用工具。
        ToolCallingChatOptions options = remaining.isEmpty() ? options() : resumedOptions(history, remaining);
        prefix.add(ToolBatchProgress.result(calls.get(questionIndex), text));
        Map<String, Object> original = ToolBatchProgress.modelMetadata(saved);
        // 回复 Run 中产生的回执仍指向原调用所在的 Run 和助手消息序号。
        String originRun = (String) saved.getMetadata().get(ConversationTranscript.TOOL_ORIGIN_RUN);
        Object originSequence = saved.getMetadata().get(ConversationTranscript.TOOL_ORIGIN_SEQUENCE);
        BatchLocation location = originRun == null ? null : new BatchLocation(originRun, ((Number) originSequence).intValue());
        if (!nodeExecution && location != null) appendTool(location.sequence(), located(prefix.get(prefix.size() - 1), location), 0);
        AssistantMessage batch = AssistantMessage.builder().parts(saved.getParts()).properties(original).build();
        List<Message> messages = new ArrayList<>(history.subList(0, history.size() - 1));
        messages.add(batch);
        state.setPendingQuestion(null);
        state.updateState(Map.of(Hook.MESSAGES, new ReplaceAllWith(messages)));
        // 提问已经是最后一个调用时，补齐批次响应即可，不再调用执行器。
        if (remaining.isEmpty()) {
            insertReceipts(state, batch, ToolResponseMessage.builder().results(prefix)
                    .metadata(receivedAt == null ? Map.of() : Map.of("receivedAt", receivedAt)).build());
            return null;
        }
        if (location == null) {
            int sequence = appendAssistant(AssistantMessage.builder().toolCalls(remaining).build());
            location = new BatchLocation(runId, sequence);
        }
        return executeBatch(state, batch, options, prefix, location, receivedAt);
    }

    private ToolCallingChatOptions resumedOptions(List<Message> history, List<AssistantMessage.ToolCall> calls) {
        Object scope = history.get(history.size() - 1).getMetadata().get(ALLOWED_TOOL_NAMES);
        if (!(scope instanceof List<?> names) || names.stream().anyMatch(name -> !(name instanceof String))) {
            throw new ToolScopeChangedException("待答批次缺少有效的原始工具范围");
        }
        // 从回复 Run 重新取上下文，只复用暂停时保存的工具名称范围。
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
        ToolCallingChatOptions defaults = ModelRequest.toolOptions(agent.model.getOptions());
        ToolCallingChatOptions.Builder<?> builder = defaults == null ? ToolCallingChatOptions.builder() : defaults.mutate();
        return builder.toolCallbacks(tools)
                .toolContext(toolContext).toolContext("agentName", agent.name)
                .toolContext(ToolCallRequestContext.SESSION_ID, sessionId).build();
    }

    /** 拦截器仅选择声明过的名称，定义和实现始终来自 Agent。 */
    private ToolCallingChatOptions limitTools(ToolCallingChatOptions options) {
        if (options == null) options = ToolCallingChatOptions.builder().build();
        ReactAgent.requireDeclaredProviderTools(options);
        Map<String, ToolCallback> declared = new LinkedHashMap<>();
        tools.forEach(tool -> declared.put(tool.getToolDefinition().name(), tool));
        List<ToolCallback> candidates = options.getToolCallbacks() == null ? List.of() : options.getToolCallbacks();
        List<ToolCallback> selected = candidates.stream().map(tool -> tool.getToolDefinition().name())
                .distinct().filter(declared::containsKey).map(declared::get).toList();
        Map<String, Object> context = new LinkedHashMap<>(toolContext);
        if (options.getToolContext() != null) context.putAll(options.getToolContext());
        context.put("agentName", agent.name);
        context.put(ToolCallRequestContext.SESSION_ID, sessionId);
        return options.mutate().toolCallbacks(selected).toolContext(context).build();
    }

    private ToolCallingChatOptions executionOptions(ToolCallingChatOptions options, int sequence) {
        return options.mutate()
                .toolContext(ToolCallRequestContext.SESSION_ID, sessionId)
                .toolContext(ToolCallRequestContext.RUN_ID, runId)
                .toolContext(ToolCallRequestContext.MODEL_ITERATION, modelIteration)
                .toolContext(ToolCallRequestContext.ASSISTANT_MESSAGE_SEQUENCE, sequence).build();
    }

    private ToolCallLifecycle lifecycle(BatchLocation location) {
        List<ToolCallLifecycleListener> listeners = new ArrayList<>(agent.toolCallListeners);
        listeners.add(AgentRunHelper.sseToolListener(events));
        return new ToolCallLifecycle(listeners, agent.toolExecutionExceptionProcessor,
                (receipt, duration) -> appendTool(location.sequence(), located(receipt, location), duration));
    }

    private record BatchLocation(String runId, int sequence) {}

    private record Outcome(AssistantMessage reply, WorkflowStartRequested workflow, int assistantSequence, List<ToolResultPart> unwritten) {
        Outcome(AssistantMessage reply) { this(reply, null, 0, List.of()); }
    }

    private Outcome iterate(OverAllState state) {
        while (modelIteration < agent.maxIterations) {
            state.setModelIteration(modelIteration + 1);
            ToolCallingChatOptions options = options();
            config.context().put(Hook.MODEL_OPTIONS, options);
            runHooks(agent.hooks, ModelHook.class, state, hook -> hook.beforeModel(state, config));
            Map<String, Object> requestContext = state.modelContext();
            requestContext.putAll(config.metadata());
            AtomicReference<ModelRequest> executedRequest = new AtomicReference<>();
            Prompt prompt = new Prompt(ConversationTranscript.copyMessages(state.messages()), options);
            ChatResponse response = callModel(prompt, requestContext, executedRequest);
            AssistantMessage reply = requireAssistant(response);
            agent.agentToolCallingManager.validateToolCalls(reply);
            state.updateState(Map.of(Hook.MESSAGES, reply));
            runHooks(agent.afterHooks, ModelHook.class, state, hook -> hook.afterModel(state, config));
            // Hook 可以替换助手消息；以最终消息和实际采用的模型请求重新校验整批。
            reply = latestAssistant(state);
            agent.agentToolCallingManager.validateToolCalls(reply);
            ToolCallingChatOptions effectiveOptions = executedRequest.get().getOptions();
            // 所有工具名必须在实际提供的列表中，否则在运行任何工具回调和写入工具回执前停止。
            requireAvailableTools(reply.getToolCalls(), effectiveOptions.getToolCallbacks());
            if (!reply.hasToolCalls()) {
                runHooks(agent.afterHooks, AgentHook.class, state, hook -> hook.afterAgent(state, config));
                return new Outcome(latestAssistant(state));
            }
            // 先保留调用方消息，后续每条回执按该消息序号与原调用 ID 配对。
            int sequence = appendAssistant(reply);
            AgentRunHelper.publish(events, AgentEventTypeEnum.MODEL_COMPLETED, sessionId, modelIteration, reply.getText(), null, null);
            Outcome paused = executeBatch(state, reply, effectiveOptions, new ArrayList<>(), new BatchLocation(runId, sequence), null);
            if (paused != null) return paused;
        }
        return null;
    }

    private Outcome executeBatch(OverAllState state, AssistantMessage batch, ToolCallingChatOptions options,
            List<ToolResultPart> prefix, BatchLocation location, String receivedAt) {
        List<AssistantMessage.ToolCall> calls = batch.getToolCalls();
        // 初次执行前序为空；恢复时前序已包含用户答复，所以这里只执行后缀。
        AssistantMessage remaining = AssistantMessage.builder().toolCalls(calls.subList(prefix.size(), calls.size())).build();
        try {
            prefix.addAll(agent.agentToolCallingManager.executeToolCalls(executionOptions(options, location.sequence()), remaining,
                    agent.toolInterceptors, new ToolCallExecutionContext(config, state), lifecycle(location)).getResults());
        } catch (BatchControl control) {
            // 控制信号携带触发点之前已完成的回执，暂停或接管都必须保留它们。
            prefix.addAll(control.receipts());
            if (control.signal() instanceof UserInputRequired ask) {
                return pause(state, batch, options, prefix, control.call(), ask, location);
            }
            if (control.signal() instanceof WorkflowStartRequested start) {
                // 这些是待提交的启动与未执行回执，由工作流绑定时一起写入。
                List<ToolResultPart> unwritten = new ArrayList<>();
                unwritten.add(ToolBatchProgress.result(control.call(), "工作流已启动"));
                for (AssistantMessage.ToolCall call : calls.subList(prefix.size() + 1, calls.size())) {
                    unwritten.add(new ToolResultPart(call.id(), call.name(), List.of(TextPart.of("工作流已接管，本次未执行")),
                            false, null, Map.of(ConversationTranscript.TOOL_SKIPPED, "true")));
                }
                // 补齐原批次的模型消息，但不会把未执行的调用当成真正完成。
                prefix.addAll(unwritten);
                insertReceipts(state, batch, ToolResponseMessage.builder().results(prefix).build());
                return new Outcome(batch, start, location.sequence(), unwritten.stream().map(receipt -> located(receipt, location)).toList());
            }
            throw control;
        }
        insertReceipts(state, batch, ToolResponseMessage.builder().results(prefix)
                .metadata(receivedAt == null ? Map.of() : Map.of("receivedAt", receivedAt)).build());
        return null;
    }

    private Outcome pause(OverAllState state, AssistantMessage batch, ToolCallingChatOptions options,
            List<ToolResultPart> prefix, AssistantMessage.ToolCall call, UserInputRequired ask, BatchLocation location) {
        PendingQuestion question = new PendingQuestion(UUID.randomUUID().toString(), call.id(), ask.question(), ask.options());
        state.setPendingQuestion(question);
        Map<String, Object> metadata = new LinkedHashMap<>(batch.getMetadata());
        metadata.put(ALLOWED_TOOL_NAMES, options.getToolCallbacks().stream().map(tool -> tool.getToolDefinition().name()).toList());
        metadata.put(ConversationTranscript.TOOL_ORIGIN_RUN, location.runId());
        metadata.put(ConversationTranscript.TOOL_ORIGIN_SEQUENCE, location.sequence());
        // 保存的是恢复所需的前序结果和工具名称，不保存原 Run 的 ToolContext。
        new ToolBatchProgress(prefix).write(metadata);
        List<Message> waiting = new ArrayList<>(state.messages());
        waiting.set(waiting.lastIndexOf(batch), AssistantMessage.builder().parts(batch.getParts()).properties(metadata).build());
        // 普通聊天对外展示问题文本；内部则保留原调用批次供回复后恢复。
        AssistantMessage visible = batch;
        if (!nodeExecution) {
            List<Message> working = new ArrayList<>(state.messages());
            String questionText = batch.getText().isBlank() ? question.question() : batch.getText() + "\n" + question.question();
            working.set(working.lastIndexOf(batch), new AssistantMessage(questionText));
            state.updateState(Map.of(Hook.MESSAGES, new ReplaceAllWith(working)));
            runHooks(agent.afterHooks, AgentHook.class, state, hook -> hook.afterAgent(state, config));
            visible = latestAssistant(state);
        }
        // 把内部等待快照放回工作状态，不能用展示文本代替待恢复的调用。
        state.updateState(Map.of(Hook.MESSAGES, new ReplaceAllWith(waiting)));
        return new Outcome(visible);
    }

    private ToolResultPart located(ToolResultPart receipt, BatchLocation location) {
        // 只有跨 Run 的回执需要显式标记来源，本 Run 回执沿用原有配对方式。
        if (runId.equals(location.runId())) return receipt;
        Map<String, String> attributes = new LinkedHashMap<>(receipt.attributes());
        attributes.put(ConversationTranscript.TOOL_ORIGIN_RUN, location.runId());
        return receipt.withAttributes(attributes);
    }

    private void insertReceipts(OverAllState state, AssistantMessage batch, ToolResponseMessage receipts) {
        List<Message> updated = new ArrayList<>(state.messages());
        // 完整工具响应紧跟原调用消息，不能将未完成批次提交给模型。
        updated.add(updated.lastIndexOf(batch) + 1, receipts);
        state.updateState(Map.of(Hook.MESSAGES, new ReplaceAllWith(updated)));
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
            // 只登记真正订阅的模型请求，未采用的备选请求不决定工具权限。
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
            // 同一次输出不能混入工具范围或上下文不同的模型请求。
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
        // 先确定响应的请求来源，再区分可见正文和供应商的思考输出。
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
        // 正文可以先发，工具执行要等模型流聚合出完整调用。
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
