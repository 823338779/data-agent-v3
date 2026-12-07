package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventTypeEnum;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.model.agent.ToolCallRequestContext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import com.dataagent.runtime.agent.OverAllState.ReplaceAllWith;
import com.dataagent.runtime.hook.AgentHook;
import com.dataagent.runtime.hook.Hook;
import com.dataagent.runtime.hook.ModelHook;
import com.dataagent.runtime.interceptor.Interceptor;
import com.dataagent.runtime.interceptor.InterceptorChain;
import com.dataagent.runtime.interceptor.StreamingModelInterceptor;
import com.dataagent.runtime.interceptor.ToolInterceptor;
import com.dataagent.runtime.helper.AgentRunHelper;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.helper.SummarizationHelper;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.model.persistence.CheckpointState.ChatOrigin;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.runtime.persistence.Saver;
import com.dataagent.runtime.toolexecutor.ToolCallExecutionContext;
import com.dataagent.runtime.workflow.ChatWorkflow;
import com.dataagent.tool.workflow.AskUserTool;
import com.dataagent.tool.workflow.UserInputRequired;
import com.dataagent.runtime.workflow.HumanInTheLoopHook;
import com.dataagent.tool.workflow.StartWorkflowTool;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import com.dataagent.runtime.workflow.StateGraph;
import com.dataagent.model.workflow.PendingQuestion;
import com.dataagent.model.workflow.WorkflowFeedback;
import com.dataagent.runtime.toolexecutor.AgentToolCallingManager;
import lombok.Setter;
import lombok.experimental.Accessors;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.messages.part.StreamingParts;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 每个实例受理一次用户提问，在本轮内循环调用模型和工具。
 * 同一会话串行执行；不同会话可并发，因此传入的模型和工具也应支持并发使用。
 */
public final class ReactAgent {

    private static final ToolCallback START_ACTION = new StartWorkflowTool();

    /** 模型执行或保存本轮结果失败时向客户端返回的说明。 */
    private static final String RUN_FAILED = "本轮未完成，请检查模型或对话存储后重试。";
    /** 迭代次数耗尽时写入运行历史的说明。 */
    private static final String RUN_LIMIT = "已达到最大执行轮次，未生成最终回答。";

    /** 构建器未指定限制时，单次提问允许的模型调用次数。 */
    private static final int DEFAULT_MAX_ITERATIONS = 100;

    /** 工具上下文使用的默认 Agent 名称。 */
    private static final String DEFAULT_NAME = "react_agent";

    /** 没有显式配置时随每次模型请求发送的系统指令。 */
    private static final String DEFAULT_SYSTEM_PROMPT = "你是一个能够使用工具完成任务的助手。根据工具结果回答，信息不足时说明限制。";

    /** 传给工具上下文的 Agent 名称。 */
    private final String name;

    /** 负责本轮推理和流式输出的模型客户端。 */
    private final ChatModel model;

    /** before 正序执行，after 逆序执行；同优先级保持声明顺序。 */
    private final List<Hook> hooks;
    private final List<Hook> afterHooks;

    /** 环绕模型请求和响应；临时请求增强不回写工作消息。 */
    private final List<ModelInterceptor> modelInterceptors;

    private final List<ToolInterceptor> toolInterceptors;

    private final List<StreamingModelInterceptor> streamingInterceptors;

    private final List<UnaryOperator<AssistantMessage>> streamingOutputFilters;

    /** 每次调用模型时放在历史记录之前的系统指令。 */
    private final String systemPrompt;

    /** 声明和执行工具，管理整批工具回执的生命周期。 */
    private final AgentToolCallingManager agentToolCallingManager;

    /** 一次用户提问允许的最大模型调用次数。 */
    private final int maxIterations;

    /** 跨提问复用的会话存储，负责登记运行并提交消息和终态。 */
    private final Saver saver;
    private final ChatWorkflow workflow;
    private final HumanInTheLoopHook humanReview;

    /** 本实例唯一受理的持久化运行 ID，登记前为空。 */
    private String runId;
    /** 当前模型调用轮次，首次发起模型请求时增至 1。 */
    private int modelIteration;
    /** 下一条待写入消息的运行内序号。序号 0 已在登记时分配给用户提问。 */
    private int nextMessageSequence = 1;
    /** 当前模型轮次已接收且尚未写入历史的可见正文，模型回调与历史写入可能在不同线程访问。 */
    private final StringBuffer pendingAssistantText = new StringBuffer();

    private ReactAgent(Builder builder) {
        Assert.hasText(builder.name, "Agent 名称不能为空");
        Assert.notNull(builder.model, "必须提供 ChatModel");
        Assert.notNull(builder.saver, "必须提供对话存储");
        this.saver = builder.saver;
        this.workflow = builder.workflow;
        this.name = builder.name;
        this.model = builder.model;
        this.hooks = builder.hooks.stream().sorted(Comparator.comparingInt(Hook::getOrder)).toList();
        this.afterHooks = new ArrayList<>(hooks);
        Collections.reverse(afterHooks);
        List<HumanInTheLoopHook> reviews = hooks.stream().filter(HumanInTheLoopHook.class::isInstance)
                .map(HumanInTheLoopHook.class::cast).toList();
        Assert.isTrue(reviews.size() <= 1, "一个 Agent 只能注册一套人工审批规则");
        this.humanReview = reviews.isEmpty() ? new HumanInTheLoopHook() : reviews.get(0);
        this.modelInterceptors = mergeInterceptors(builder, ModelInterceptor.class, Hook::getModelInterceptors);
        this.toolInterceptors = mergeInterceptors(builder, ToolInterceptor.class, Hook::getToolInterceptors);
        this.streamingInterceptors = List.copyOf(builder.streamingInterceptors);
        this.streamingOutputFilters = builder.hooks.stream().flatMap(hook -> hook.getStreamingOutputFilters().stream()).toList();
        this.systemPrompt = builder.systemPrompt;
        this.maxIterations = builder.maxIterations;
        Assert.notNull(builder.agentToolCallingManager, "必须提供工具管理器");
        this.agentToolCallingManager = builder.agentToolCallingManager;
    }

    /** 显式注册优先；Hook 提供的同名扩展只保留首次出现者，模型和工具各自合并。 */
    private static <T extends Interceptor> List<T> mergeInterceptors(Builder builder, Class<T> type,
                                                                     Function<Hook, List<T>> suppliedByHook) {
        List<T> merged = new ArrayList<>(builder.interceptors.stream().filter(type::isInstance).map(type::cast).toList());
        Set<String> names = new HashSet<>();
        merged.forEach(interceptor -> names.add(interceptor.getName()));
        for (Hook hook : builder.hooks) {
            for (T interceptor : suppliedByHook.apply(hook)) {
                if (names.add(interceptor.getName())) merged.add(interceptor);
            }
        }
        return List.copyOf(merged);
    }

    /**
     * 逐轮消费模型的真实流式输出；完整聚合并校验一轮后才允许执行工具。
     * 事件订阅独立于本轮执行，断线后的结果通过历史接口读取。
     * 同一次提问的工具调用共享上下文；调用方通过 afterAdmission 在入场事务提交后启动运行。
     */
    public synchronized Flux<AgentEvent> stream(AccountIdentity identity, String input, String sessionId, Map<String, Object> toolContext,
            WorkflowFeedback feedback, Consumer<Runnable> afterAdmission) {
        Assert.hasText(input, "用户输入不能为空");
        Assert.hasText(sessionId, "会话标识不能为空");
        Assert.state(this.runId == null, "每个 ReactAgent 只能受理一次提问");
        // 入场在 HTTP 返回 SSE 前完成，重复提交同一活动会话立即返回冲突。
        UserMessage question = new UserMessage(input);
        Instant receivedAt = Instant.now();
        RunStartContext runStart = saver.begin(identity, sessionId, question, feedback, workflow != null);
        this.runId = runStart.getRunId();
        // Run 由服务端执行；SSE 连接只消费已产生的事件。
        Sinks.Many<AgentEvent> events = Sinks.many().unicast().onBackpressureBuffer();
        afterAdmission.accept(() -> Schedulers.boundedElastic().schedule(() -> {
            try {
                execute(identity, question, receivedAt, sessionId, runStart, events::tryEmitNext, toolContext, feedback);
            } finally {
                events.tryEmitComplete();
            }
        }));
        return events.asFlux();
    }

    private void execute(AccountIdentity identity, UserMessage question, Instant receivedAt, String sessionId, RunStartContext runStart, Consumer<AgentEvent> events,
            Map<String, Object> toolContext, WorkflowFeedback feedback) {
        try {
            OverAllState state = new OverAllState(runStart.getState());
            if (!runStart.isCheckpointRestored() && StringUtils.hasText(this.systemPrompt)) {
                state.updateState(Map.of(Hook.MESSAGES, new SystemMessage(this.systemPrompt)));
            }
            Map<String, Object> waiting = state.workflow();
            boolean chatReply = ChatWorkflow.CHAT_WAIT.equals(waiting.get("nextNode"));
            ChatOrigin origin = runStart.getState().system().chatOrigin();
            if (origin == null) origin = chatReply
                    ? new ChatOrigin((String) waiting.get("originalQuestion"), (String) waiting.get("askedAt"))
                    : new ChatOrigin(question.getText(), receivedAt.toString());
            if (!chatReply && state.chatPending() == null) state.updateState(Map.of(Hook.MESSAGES, question));
            RunnableConfig config = new RunnableConfig(sessionId,
                    Map.of(ToolCallRequestContext.RUN_ID, runId, RunnableConfig.AGENT_NAME_KEY, name,
                            ToolCallRequestContext.SESSION_ID, sessionId));
            AgentRunHelper.publish(events, AgentEventTypeEnum.STARTED, sessionId, 0, null, null, null);
            runHooks(hooks, AgentHook.class, state, hook -> hook.beforeAgent(state, config));
            boolean approvedStart = false;
            String confirmation = question.getText();
            if (state.chatPending() != null) {
                ToolCallingChatOptions available = agentToolCallingManager.modelOptions(model.getOptions(), name, sessionId, toolContext);
                List<Message> messages = humanReview.resumeChatBatch(runStart.getState().system().messages(), state.chatPending(),
                        feedback, question.getText(), receivedAt, available.getToolCallbacks(),
                        (calls, approved) -> executeResumedTools(identity, state, sessionId, config, available, events, calls, approved));
                state.updateState(Map.of(Hook.MESSAGES, new ReplaceAllWith(messages)));
                state.setChatPending(null, null);
            } else if (chatReply) {
                StateGraph.Checkpoint saved = StateGraph.Checkpoint.restore(waiting)
                        .withReply(feedback, question.getText(), receivedAt);
                approvedStart = resumeChatTools(identity, saved, state, sessionId, config, toolContext, events);
                if (waiting.containsKey("startWorkflow")) {
                    ToolResponseMessage answers = (ToolResponseMessage) state.messages().get(state.messages().size() - 1);
                    confirmation = answers.getResponses().stream().filter(r -> r.id().equals(feedback.toolCallId()))
                            .findFirst().orElseThrow().responseData();
                }
                state.saveWorkflow(Map.of());
            }
            boolean canStart = chatReply && workflow != null && workflow.description().equals(waiting.get("startWorkflow"));
            while (modelIteration < this.maxIterations) {
                state.setModelIteration(modelIteration + 1);
                ToolCallingChatOptions options = agentToolCallingManager.modelOptions(
                        model.getOptions(), name, sessionId, toolContext);
                var checkpoint = state.workflow();
                boolean awaitingFeedback = !checkpoint.isEmpty() && !StateGraph.END.equals(checkpoint.get("nextNode"));
                if (!awaitingFeedback) {
                    List<ToolCallback> actions = new ArrayList<>(options.getToolCallbacks());
                    if (actions.stream().noneMatch(tool -> AskUserTool.NAME.equals(tool.getToolDefinition().name()))) {
                        actions.add(workflow == null ? new AskUserTool("向用户提出问题，等待回答后继续聊天。")
                                : new AskUserTool("向用户提问。适用于「" + workflow.description()
                                        + "」的请求，先询问用户是否启动该工作流，并设置 confirmWorkflowStart=true。普通追问省略该字段。"));
                    }
                    if (canStart) actions.add(START_ACTION);
                    options = options.mutate().toolCallbacks(actions).build();
                }
                config.context().put(Hook.MODEL_OPTIONS, options);
                runHooks(hooks, ModelHook.class, state, hook -> hook.beforeModel(state, config));
                Map<String, Object> requestContext = state.modelContext();
                requestContext.putAll(config.metadata().orElseGet(Map::of));
                AtomicReference<ModelRequest> executedRequest = new AtomicReference<>();
                Prompt prompt = new Prompt(ConversationTranscript.copyMessages(state.messages()), options);
                ChatResponse response;
                AssistantMessage reply;
                ToolCallingChatOptions nodeOptions = options;
                ChatWorkflow.NodeAgent nodeAgent = (messages, tools) -> {
                    Prompt childPrompt = new Prompt(messages, nodeOptions.mutate().toolCallbacks(tools).build());
                    AssistantMessage output = requireAssistant(callModel(childPrompt, requestContext, executedRequest, sessionId, events, false));
                    agentToolCallingManager.validateToolCalls(output);
                    return output;
                };
                if (approvedStart) {
                    ChatWorkflow.StartRequest request = new ChatWorkflow.StartRequest((String) waiting.get("originalQuestion"),
                            Instant.parse((String) waiting.get("askedAt")), (String) waiting.get("confirmation"),
                            Instant.parse((String) waiting.get("confirmedAt")));
                    ChatWorkflow.Reply result = workflow.start(request, identity.userId(), state.messages(), nodeAgent);
                    state.saveWorkflow(result.checkpoint());
                    reply = new AssistantMessage(result.text());
                    response = new ChatResponse(List.of(new Generation(reply)));
                    approvedStart = false;
                } else if (awaitingFeedback) {
                    StateGraph.Checkpoint saved = StateGraph.Checkpoint.restore(checkpoint)
                            .withReply(feedback, question.getText(), receivedAt);
                    ChatWorkflow.Reply result = workflow.resume(saved, identity.userId(), state.messages(), nodeAgent);
                    state.saveWorkflow(result.checkpoint());
                    reply = new AssistantMessage(result.text());
                    response = new ChatResponse(List.of(new Generation(reply)));
                } else {
                    response = callModel(prompt, requestContext, executedRequest, sessionId, events, true);
                    reply = requireAssistant(response);
                    List<AssistantMessage.ToolCall> calls = reply.getToolCalls();
                    agentToolCallingManager.validateToolCalls(reply);
                    if (calls.stream().anyMatch(call -> StartWorkflowTool.NAME.equals(call.name()))) {
                        Assert.state(canStart && calls.size() == 1 && executedRequest.get().getOptions().getToolCallbacks().contains(START_ACTION), "启动工作流需要对本次邀请的明确答复并单独调用");
                        if (humanReview.allowedDecisions(START_ACTION).isEmpty()) {
                            ChatWorkflow.StartRequest request = new ChatWorkflow.StartRequest((String) waiting.get("originalQuestion"),
                                    Instant.parse((String) waiting.get("askedAt")), confirmation, receivedAt);
                            ChatWorkflow.Reply result = workflow.start(request, identity.userId(), state.messages(), nodeAgent);
                            state.updateState(Map.of(Hook.MESSAGES, List.of(reply, toolAnswer(calls.get(0), "已启动工作流"))));
                            state.saveWorkflow(result.checkpoint());
                            reply = new AssistantMessage(result.text());
                        }
                    }
                }
                state.setModelIteration(modelIteration);
                state.updateState(Map.of(Hook.MESSAGES, reply));
                runHooks(afterHooks, ModelHook.class, state, hook -> hook.afterModel(state, config));
                reply = latestAssistant(state);
                response = new ChatResponse(List.of(new Generation(reply, response.getResult().getMetadata())), response.getMetadata());
                agentToolCallingManager.validateToolCalls(reply);
                List<Message> pendingHistory = null;
                if (reply.hasToolCalls()) {
                    List<Message> history = new ArrayList<>(prompt.getInstructions());
                    history.add(reply);
                    PendingQuestion pending = askChatQuestion(reply, executedRequest.get(), config, state);
                    Map<String, Object> waitingForHuman = pending == null
                            ? humanReview.interrupt(ChatWorkflow.CHAT_WAIT, sessionId, modelIteration,
                                    history, executedRequest.get().getOptions().getToolCallbacks(), List.of()) : Map.of();
                    String visibleAnswer = null;
                    if (pending != null) {
                        pendingHistory = history;
                        state.setChatPending(pending, workflow == null ? null : origin);
                        visibleAnswer = reply.getText().isBlank() ? pending.question() : reply.getText() + "\n" + pending.question();
                    }
                    if (!waitingForHuman.isEmpty()) {
                        Map<String, Object> pause = new LinkedHashMap<>(waitingForHuman);
                        pause.put("nextNode", ChatWorkflow.CHAT_WAIT);
                        pause.put("originalQuestion", origin.question());
                        pause.put("askedAt", origin.askedAt());
                        if (reply.getToolCalls().stream().anyMatch(call -> StartWorkflowTool.NAME.equals(call.name()))) {
                            Assert.state(canStart && reply.getToolCalls().size() == 1, "启动审批缺少用户的启动确认");
                            pause.put("requestedWorkflow", workflow.description());
                            pause.put("confirmation", confirmation);
                            pause.put("confirmedAt", receivedAt.toString());
                        }
                        if (workflow != null && reply.getToolCalls().stream().anyMatch(call ->
                                AskUserTool.NAME.equals(call.name()) && AskUserTool.confirmsWorkflowStart(call))) {
                            pause.put("startWorkflow", workflow.description());
                        }
                        state.saveWorkflow(pause);
                        visibleAnswer = (String) pause.get("answer");
                    }
                    if (visibleAnswer != null) {
                        List<Message> visible = new ArrayList<>(state.messages());
                        int position = visible.lastIndexOf(reply);
                        reply = new AssistantMessage(visibleAnswer);
                        visible.set(position, reply);
                        state.updateState(Map.of(Hook.MESSAGES, new ReplaceAllWith(visible)));
                    }
                }
                canStart = false;
                if (!reply.hasToolCalls()) {
                    runHooks(afterHooks, AgentHook.class, state, hook -> hook.afterAgent(state, config));
                    reply = latestAssistant(state);
                    if (pendingHistory != null) state.updateState(Map.of(Hook.MESSAGES, new ReplaceAllWith(pendingHistory)));
                    saver.finishCompleted(identity, runId, nextMessageSequence, modelIteration, state.checkpoint(), reply);
                    AgentRunHelper.publish(events, AgentEventTypeEnum.MODEL_COMPLETED, sessionId, modelIteration, reply.getText(), null, null);
                    events.accept(new AgentEvent(AgentEventTypeEnum.COMPLETED, sessionId, modelIteration, reply.getText(), null,
                            AgentTerminalStatus.COMPLETED, state.chatPending() != null ? state.chatPending() : PendingQuestion.fromWorkflow(state.workflow())));
                    return;
                }
                int assistantMessageSequence = appendAssistant(identity, reply);
                AgentRunHelper.publish(events, AgentEventTypeEnum.MODEL_COMPLETED, sessionId, modelIteration, reply.getText(), null, null);
                // afterModel 的状态更新参与后续工具轮次，临时模型指令不回填到工作消息。
                Prompt toolPrompt = new Prompt(prompt.getInstructions(), executedRequest.get().getOptions());
                Prompt execution = agentToolCallingManager.prepareToolExecution(toolPrompt, sessionId, runId, modelIteration,
                        assistantMessageSequence, events, (receipt, durationMs) -> appendTool(identity, assistantMessageSequence, receipt, durationMs));
                List<Message> toolHistory = agentToolCallingManager.executeReviewedTools(execution, response, toolInterceptors,
                        new ToolCallExecutionContext(config, state), humanReview, Set.of())
                        .conversationHistory();
                // 回执紧跟工具调用，避免 afterModel 追加的指令拆散配对消息。
                List<Message> updatedMessages = new ArrayList<>(state.messages());
                updatedMessages.add(updatedMessages.lastIndexOf(reply) + 1, toolHistory.get(toolHistory.size() - 1));
                state.updateState(Map.of(Hook.MESSAGES, new ReplaceAllWith(updatedMessages)));
            }
            finishAtIterationLimit(identity, sessionId, events);
        } catch (ModelIterationLimit limit) {
            finishAtIterationLimit(identity, sessionId, events);
        } catch (RuntimeException failure) {
            AgentRunHelper.logFailure(failure);
            finishAbnormally(identity, ConversationRunStatus.FAILED, RUN_FAILED);
            AgentRunHelper.publish(events, AgentEventTypeEnum.ERROR, sessionId, modelIteration, RUN_FAILED, null,
                    AgentTerminalStatus.FAILED);
        }
    }

    private static final class ModelIterationLimit extends RuntimeException {}

    private PendingQuestion askChatQuestion(AssistantMessage batch, ModelRequest request, RunnableConfig config, OverAllState state) {
        List<AssistantMessage.ToolCall> asks = batch.getToolCalls().stream().filter(c -> AskUserTool.NAME.equals(c.name())).toList();
        if (asks.isEmpty()) return null;
        Assert.isTrue(asks.size() == 1, "每个批次只能有一个待答问题");
        AssistantMessage.ToolCall ask = asks.get(0);
        if (workflow != null && AskUserTool.confirmsWorkflowStart(ask)) return null;
        List<PendingQuestion.Review> reviews = new ArrayList<>();
        for (AssistantMessage.ToolCall call : batch.getToolCalls()) {
            ToolCallback tool = request.getOptions().getToolCallbacks().stream()
                    .filter(t -> t.getToolDefinition().name().equals(call.name())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("提问批次包含未提供的工具：" + call.name()));
            List<String> allowed = call.id().equals(ask.id()) ? List.of(WorkflowFeedback.Result.RESPONDED.name())
                    : humanReview.allowedDecisions(tool).stream().map(Enum::name).toList();
            if (!allowed.isEmpty()) reviews.add(new PendingQuestion.Review(call.id(), call.name(), call.arguments(), allowed));
        }
        UserInputRequired signal = agentToolCallingManager.invokeAskUser(request.toPrompt(), ask, toolInterceptors,
                new ToolCallExecutionContext(config, state));
        return new PendingQuestion(UUID.randomUUID().toString(), ask.id(), signal.question(), signal.options(), reviews);
    }

    private void finishAtIterationLimit(AccountIdentity identity, String sessionId, Consumer<AgentEvent> events) {
        finishIncomplete(identity, ConversationRunStatus.ITERATION_LIMIT, RUN_LIMIT);
        AgentRunHelper.publish(events, AgentEventTypeEnum.COMPLETED, sessionId, modelIteration, null, null,
                AgentTerminalStatus.ITERATION_LIMIT);
    }

    private static ToolResponseMessage toolAnswer(AssistantMessage.ToolCall call, String text) {
        return ToolResponseMessage.builder().results(List.of(ToolResultPart.of(
                new ToolResponseMessage.ToolResponse(call.id(), call.name(), text)))).build();
    }

    /** 恢复发问时的模型历史。公开聊天已有本次用户消息，模型只接收与原调用配对的工具回执。 */
    private boolean resumeChatTools(AccountIdentity identity, StateGraph.Checkpoint saved, OverAllState state, String sessionId,
            RunnableConfig config, Map<String, Object> toolContext, Consumer<AgentEvent> events) {
        ToolCallingChatOptions options = agentToolCallingManager.modelOptions(model.getOptions(), name, sessionId, toolContext);
        List<ToolCallback> available = new ArrayList<>(options.getToolCallbacks());
        if (workflow != null && workflow.description().equals(saved.state().get("requestedWorkflow"))) available.add(START_ACTION);
        AtomicBoolean approvedStart = new AtomicBoolean();
        List<Message> messages = humanReview.resume(ChatWorkflow.CHAT_WAIT, saved.state(), available, (calls, approved) -> {
            if (calls.size() == 1 && StartWorkflowTool.NAME.equals(calls.get(0).name())) {
                Assert.state(available.contains(START_ACTION) && approved.contains(calls.get(0)), "缺少工作流启动审批");
                approvedStart.set(true);
                return toolAnswer(calls.get(0), "已获准启动工作流").getResults();
            }
            return executeResumedTools(identity, state, sessionId, config, options, events, calls, approved);
        });
        state.updateState(Map.of(Hook.MESSAGES, new ReplaceAllWith(messages)));
        return approvedStart.get();
    }

    private List<ToolResultPart> executeResumedTools(AccountIdentity identity, OverAllState state, String sessionId,
            RunnableConfig config, ToolCallingChatOptions options, Consumer<AgentEvent> events,
            List<AssistantMessage.ToolCall> calls, Set<AssistantMessage.ToolCall> approved) {
        AssistantMessage tools = AssistantMessage.builder().toolCalls(calls).build();
        int sequence = appendAssistant(identity, tools);
        Prompt execution = agentToolCallingManager.prepareToolExecution(new Prompt(state.messages(), options), sessionId, runId,
                modelIteration, sequence, events, (receipt, duration) -> appendTool(identity, sequence, receipt, duration));
        List<Message> executed = agentToolCallingManager.executeReviewedTools(execution,
                new ChatResponse(List.of(new Generation(tools))), toolInterceptors, new ToolCallExecutionContext(config, state),
                humanReview, approved).conversationHistory();
        return ((ToolResponseMessage) executed.get(executed.size() - 1)).getResults();
    }

    private ChatResponse callModel(Prompt prompt, Map<String, Object> context, AtomicReference<ModelRequest> executedRequest,
            String sessionId, Consumer<AgentEvent> events, boolean streamText) {
        if (modelIteration >= maxIterations) throw new ModelIterationLimit();
        context.put(ToolCallRequestContext.MODEL_ITERATION, ++modelIteration);
        var request = ModelRequest.fromPrompt(prompt, context);
        executedRequest.set(request);
        AgentRunHelper.publish(events, AgentEventTypeEnum.MODEL_STARTED, sessionId, modelIteration, null, null, null);
        ModelCallHandler handler = InterceptorChain.chainModelInterceptors(modelInterceptors, effective -> {
            Flux<ChatResponse> source = Flux.defer(() -> {
                executedRequest.set(effective);
                return model.stream(SummarizationHelper.forInference(effective.toPrompt()));
            });
            return ModelResponse.of(InterceptorChain.applyStreamingInterceptors(streamingInterceptors, source, effective));
        });
        var response = streamModel(handler.call(request), sessionId, events, streamText);
        return response;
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

    private void finishAbnormally(AccountIdentity identity, ConversationRunStatus status, String note) {
        try {
            finishIncomplete(identity, status, note);
        } catch (RuntimeException failure) {
            // DB 失联时不能假报成功；未提交的 Run 由后续冷启动标记中断。
            AgentRunHelper.logFailure(failure);
        }
    }

    private ChatResponse streamModel(ModelResponse modelResponse, String sessionId, Consumer<AgentEvent> events, boolean streamText) {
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
        Flux<ChatResponse> visible = source.map(this::separateLegacyReasoning);
        if (!streamingOutputFilters.isEmpty()) visible = filterCompleteReply(visible);
        Flux<ChatResponse> chunks = visible.doOnNext(chunk -> {
            if (!streamText || chunk.getResult() == null) {
                return;
            }
            AssistantMessage output = chunk.getResult().getOutput();
            if (Boolean.TRUE.equals(output.getMetadata().get("isThought"))) {
                return;
            }
            if (!streamingOutputFilters.isEmpty()) {
                publishText(output.getText(), sessionId, events);
                return;
            }
            for (MessagePart part : output.getParts()) {
                if (part instanceof TextPart text && !text.text().isEmpty()
                        && (StreamingParts.partIndex(part) == null || StreamingParts.isPartial(part))) {
                    publishText(text.text(), sessionId, events);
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
                        for (UnaryOperator<AssistantMessage> filter : streamingOutputFilters) output = filter.apply(output);
                        return new ChatResponse(List.of(new Generation(output, generation.getMetadata())), response.getMetadata());
                    }).flux();
        });
    }

    private void publishText(String text, String sessionId, Consumer<AgentEvent> events) {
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

    private int appendAssistant(AccountIdentity identity, AssistantMessage message) {
        int assistantMessageSequence = nextMessageSequence;
        saver.appendAssistant(identity, runId, nextMessageSequence, modelIteration, message);
        nextMessageSequence++;
        pendingAssistantText.setLength(0);
        return assistantMessageSequence;
    }

    private void appendTool(AccountIdentity identity, int assistantMessageSequence, ToolResultPart receipt, long durationMs) {
        // 执行线程被中断时仍保留已经返回的工具回执。
        boolean interrupted = Thread.interrupted();
        try {
            saver.appendToolResult(identity, runId, nextMessageSequence, modelIteration, assistantMessageSequence, receipt, durationMs);
            nextMessageSequence++;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private void finishIncomplete(AccountIdentity identity, ConversationRunStatus status, String note) {
        boolean interrupted = Thread.interrupted();
        try {
            AssistantMessage partialMessage = pendingAssistantText.isEmpty()
                    ? null : new AssistantMessage(pendingAssistantText.toString());
            saver.finishIncomplete(identity, runId, status, note, nextMessageSequence, modelIteration, partialMessage);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /**
     * 配置单轮 Agent 使用的模型、存储和工具管理器。
     */
    @Setter
    @Accessors(fluent = true)
    public static final class Builder {

        /** 写入此构建器创建的 Agent 的工具上下文名称。 */
        private String name = DEFAULT_NAME;

        /** 供新建 Agent 共用的模型客户端。 */
        private ChatModel model;

        /** AgentHook 和 ModelHook 统一注册。 */
        private List<Hook> hooks = List.of();

        /** 模型与工具的环绕拦截器，首个注册者为最外层。 */
        private List<Interceptor> interceptors = List.of();

        private List<StreamingModelInterceptor> streamingInterceptors = List.of();

        /** 注入会话与执行状态的 Saver；复用同一实例及 sessionId 可延续对话。 */
        private Saver saver;

        private ChatWorkflow workflow;

        public Builder workflow(ChatWorkflow workflow) {
            this.workflow = workflow;
            return this;
        }

        /** 应用于新建 Agent 的系统指令。 */
        private String systemPrompt = DEFAULT_SYSTEM_PROMPT;

        /** 本 Agent 使用的工具管理器。默认没有注册工具。 */
        private AgentToolCallingManager agentToolCallingManager = new AgentToolCallingManager.Builder().build();

        /** 新建 Agent 在单次提问中允许的模型调用次数。 */
        private int maxIterations = DEFAULT_MAX_ITERATIONS;

        public Builder() {}

        public Builder hooks(Hook... hooks) { return hooks(List.of(hooks)); }

        public Builder hooks(List<? extends Hook> hooks) {
            this.hooks = List.copyOf(hooks);
            return this;
        }

        public Builder interceptors(Interceptor... interceptors) { return interceptors(List.of(interceptors)); }

        public Builder interceptors(List<? extends Interceptor> interceptors) {
            this.interceptors = List.copyOf(interceptors);
            return this;
        }

        public Builder streamingInterceptors(StreamingModelInterceptor... interceptors) {
            return streamingInterceptors(List.of(interceptors));
        }

        public Builder streamingInterceptors(List<StreamingModelInterceptor> interceptors) {
            this.streamingInterceptors = List.copyOf(interceptors);
            return this;
        }

        public Builder maxIterations(int maxIterations) {
            Assert.isTrue(maxIterations > 0, "最大迭代次数必须大于 0");
            this.maxIterations = maxIterations;
            return this;
        }

        public ReactAgent build() {
            return new ReactAgent(this);
        }
    }
}
