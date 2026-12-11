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
    /** 发生未预期运行异常时对外返回的兜底提示文案。 */
    private static final String RUN_FAILED = "本轮未完成，请检查模型或对话存储后重试。";
    /** 附加在每个流式 chunk 元数据上的内部键，用于反查该响应对应的模型请求与工具权限。 */
    private static final String MODEL_REQUEST_ID = "runtime.modelRequestId";
    /** 所属的 ReactAgent 配置载体。 */
    private final ReactAgent agent;
    /** 当前发起请求的账号身份，用于持久化隔离和权限审计。 */
    private final AccountIdentity identity;
    /** 当前会话标识。 */
    private final String sessionId;
    /** 本次运行唯一标识。 */
    private final String runId;
    /** 透传给各个工具回调的业务上下文（如账号、环境等）。 */
    private final Map<String, Object> toolContext;
    /** 向外推送运行期事件的消费者（顶层聊天推全量事件，工作流节点仅透出工具事件）。 */
    private final Consumer<AgentEvent> eventConsumer;
    /** 标记当前是否处于工作流节点内部执行。 */
    private final boolean workflowNodeExecution;
    /** 本次循环允许使用的工具列表。 */
    private final List<ToolCallback> tools;
    /** 构造每次迭代上下文的基础模板。 */
    private final AgentRunContext baseContext;
    /** 当前循环内已消耗的模型调用轮次。 */
    private int modelIteration;
    /** 整次 Run 共享的持久化消息递增序号。 */
    private final AtomicInteger nextMessageSequence;
    /** 整次 Run 共享的模型调用总轮次（工作流多节点时跨节点累计）。 */
    private final AtomicInteger runModelIteration;
    /** 缓存当前流式输出中尚未落库的增量正文，便于异常中断时保存部分回答。 */
    private final StringBuffer pendingAssistantText = new StringBuffer();

    /** 初始化一次独立的 ReAct 循环实例。 */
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
                // 节点透出的工具事件使用整次 Run 的全局轮次号，保证前端展示连续。
                event.setModelIteration(runModelIteration.get());
                eventConsumer.accept(event);
            }
        };
        this.workflowNodeExecution = workflowNodeExecution;
        this.tools = tools;
        // 初始化轮次与消息序号均为 0 的基础运行上下文。
        this.baseContext = new AgentRunContext(sessionId, runId, agent.agentName, 0, 0, toolContext);
    }

    /** 顶层聊天主入口：恢复快照、处理澄清答复、驱动模型迭代，并落库终态或交接工作流。 */
    void chat(String input, QuestionReply questionReply, RunStartContext start, Instant receivedAt, Map<String, ReactAgent.WorkflowStarter> workflows) {
        try {
            // 从启动上下文携带的快照副本构造可变工作状态。
            AgentState state = new AgentState(start.getCheckpointState());
            // 系统提示词只在会话没有恢复快照时初始化，续答沿用已存消息。
            if (!start.isCheckpointRestored() && StringUtils.hasText(agent.systemPrompt)) {
                state.appendMessage(new SystemMessage(agent.systemPrompt));
            }
            // 澄清答复不是一条新的模型提问；恢复时它会作为原工具调用的回执。
            if (state.pendingQuestion() == null) state.appendMessage(new UserMessage(input));
            // 通知订阅方本次 Run 正式开始。
            AgentRunSupport.publish(eventConsumer, AgentEventType.STARTED, sessionId, 0, null, null, null);
            // 正序执行所有 AgentHook 的前置钩子。
            runHooks(agent.hooks, AgentHook.class, hook -> hook.beforeAgent(state, baseContext));
            // 先处理已领取的待答批次，只有没有新暂停或接管时才进入模型循环。
            ReactLoopOutcome outcome = state.getPendingToolBatch() == null ? null
                    : resume(state, start.getCheckpointState().executionState().messages(), state.getPendingToolBatch(), questionReply, input, receivedAt.toString());
            // 若恢复阶段未直接产生终态/暂停/交接，则进入常规 ReAct 模型迭代循环。
            if (outcome == null) outcome = doReact(state);
            if (outcome == null) {
                // 返回 null 代表耗尽最大迭代轮次，按迭代上限终态收尾。
                finishAtIterationLimit();
            } else if (outcome.workflowHandoff() != null) {
                // 顶层聊天把当前已受理 Run 交给工作流，不再走普通聊天的收尾分支。
                ToolBatchOutcome.WorkflowHandoff startWorkflow = outcome.workflowHandoff();
                ReactAgent.WorkflowStarter workflow = workflows.get(startWorkflow.workflowName());
                Assert.state(workflow != null, "请选择当前运行已注册的工作流");
                workflow.start(startWorkflow.confirmedRequest(), eventConsumer, nextMessageSequence.get(), modelIteration, state.checkpoint(),
                        outcome.assistantMessageSequence(), outcome.uncommittedReceipts());
            } else {
                // 拿到最终对外展示的助手消息（可能是正常回答，也可能是 ask_user 转换后的提问文本）。
                AssistantMessage reply = outcome.assistantMessage();
                // 先落库答复及快照，再发布终态；未提交的待答问题不能出现在前端。
                agent.conversationStore.finishCompleted(identity, runId, nextMessageSequence.get(), modelIteration, state.checkpoint(), reply);
                AgentRunSupport.publish(eventConsumer, AgentEventType.MODEL_COMPLETED, sessionId, modelIteration, reply.getText(), null, null);
                eventConsumer.accept(new AgentEvent(AgentEventType.COMPLETED, sessionId, modelIteration, reply.getText(), null,
                        AgentTerminalStatus.COMPLETED, state.pendingQuestion()));
            }
        } catch (RuntimeException failure) {
            // 记录完整堆栈便于排查。
            AgentRunSupport.logFailure(failure);
            // 工具范围变更属于可向用户明示的业务原因，其余异常统一返回兜底文案。
            String note = failure instanceof ToolScopeChangedException ? failure.getMessage() : RUN_FAILED;
            // 将本次 Run 标记为 FAILED 并尽量保存已流出的部分正文。
            finishAbnormally(ConversationRunStatus.FAILED, note);
            // 向前端发布错误终态事件。
            AgentRunSupport.publish(eventConsumer, AgentEventType.ERROR, sessionId, modelIteration, note, null, AgentTerminalStatus.FAILED);
        }
    }

    /** 工作流节点子执行入口：从节点帧恢复或初始化消息，返回节点产出或新的待答断点。 */
    ReactNodeOutcome run(WorkflowReactState frame, WorkflowUserAnswer answer, String input) {
        // 节点从当前访问的帧恢复模型轮次，用户回复不会重置迭代预算。
        modelIteration = frame.modelIterationCount();
        // 基于节点帧中的消息历史构建隔离的工作状态。
        AgentState state = new AgentState(frame.messages());
        // 首次进入该节点时初始化系统提示词、节点指令消息并触发 beforeAgent 钩子。
        if (frame.messages().isEmpty()) {
            state.appendMessage(new SystemMessage(agent.systemPrompt));
            state.appendMessage(new UserMessage(input));
            runHooks(agent.hooks, AgentHook.class, hook -> hook.beforeAgent(state, baseContext.withModelIteration(modelIteration)));
        }
        // 若该节点此前因 ask_user 暂停，则先注入用户回答并续跑剩余工具批次。
        ReactLoopOutcome outcome = frame.pendingToolBatch() == null ? null
                : resume(state, frame.messages(), frame.pendingToolBatch(), answer.questionReply(), answer.answerText(), answer.receivedAt());
        // 恢复后若未再次暂停，继续执行模型迭代循环。
        if (outcome == null) outcome = doReact(state);
        // 节点耗尽轮次预算时抛出异常，交由工作流驱动器统一写入 Run 终态。
        if (outcome == null) throw new ReactIterationLimitException(modelIteration);
        // 没有新的待答断点说明节点已完成，直接返回模型最终回答文本。
        if (state.getPendingToolBatch() == null) return new ReactNodeOutcome(outcome.assistantMessage().getText(), null, null);
        // 把节点消息、轮次和断点交给驱动器保存，不写成普通聊天的快照。
        return new ReactNodeOutcome(null, new WorkflowReactState(frame.nodeVisitId(), agent.agentName, state.messages(), modelIteration,
                state.getPendingToolBatch()), state.pendingQuestion());
    }

    /** 恢复因 ask_user 暂停的工具批次：校验回答匹配、补齐提问回执并继续执行同一批次的剩余工具。 */
    private ReactLoopOutcome resume(AgentState state, List<Message> history, PendingToolBatch pending, QuestionReply questionReply,
            String text, String receivedAt) {
        // 校验用户回复的 questionId 是否与当前待答问题匹配，防止过期或错位提交。
        if (!pending.pendingQuestion().matches(questionReply)) throw new StaleQuestionReplyException();
        // 用户回答正文不能为空白。
        Assert.hasText(text, "用户回答不能为空");
        // 快照末尾是原工具批次，已完成的前序回执记录在断点里。
        AssistantMessage toolCallMessage = (AssistantMessage) history.get(history.size() - 1);
        // 核对断点中的前序回执、提问位置与原助手消息中的工具调用一致。
        pending.verifyAgainst(toolCallMessage);
        List<AssistantMessage.ToolCall> calls = toolCallMessage.getToolCalls();
        // 复制前序已完成回执列表，准备追加本次问答回执与后续工具回执。
        List<ToolResultPart> completedReceipts = new ArrayList<>(pending.completedReceipts());
        // 前序回执的数量就是提问调用的位置；回答补上提问回执，不重跑前序工具。
        int questionIndex = completedReceipts.size();
        // 切出提问之后的剩余工具调用列表。
        List<AssistantMessage.ToolCall> remainingToolCalls = calls.subList(questionIndex + 1, calls.size());
        // 先验证后续工具仍在允许范围，再写入本次问答回执或调用工具。
        ToolCallingChatOptions options = remainingToolCalls.isEmpty() ? options() : resumedOptions(pending.allowedToolNames(), remainingToolCalls);
        // 将用户的自然语言回答封装为对应 ask_user 调用的工具回执。
        completedReceipts.add(ConversationTranscript.toolResult(calls.get(questionIndex), text));
        // 回复 Run 中产生的回执仍指向原调用所在的 Run 和助手消息序号。
        ToolBatchOrigin location = pending.originRunId() == null ? null
                : new ToolBatchOrigin(pending.originRunId(), pending.originAssistantMessageSequence());
        // 若已知原调用位置，立即把问答回执持久化到对话存储（耗时记为 0）。
        if (location != null) appendTool(location.originAssistantMessageSequence(), located(completedReceipts.get(completedReceipts.size() - 1), location), 0);
        // 清除当前待答断点，并把工作消息恢复为暂停前的完整历史。
        state.setPendingToolBatch(null);
        state.replaceMessages(history);
        // 提问已经是最后一个调用时，补齐批次响应即可，不再调用执行器。
        if (remainingToolCalls.isEmpty()) {
            insertReceipts(state, toolCallMessage, ToolResponseMessage.builder().results(completedReceipts)
                    .metadata(receivedAt == null ? Map.of() : Map.of("receivedAt", receivedAt)).build());
            return null;
        }
        // 兼容旧快照未记录原调用位置的场景：在当前 Run 补一条助手调用消息作为锚点。
        if (location == null) {
            int messageSequence = appendAssistant(AssistantMessage.builder().toolCalls(remainingToolCalls).build());
            location = new ToolBatchOrigin(runId, messageSequence);
        }
        // 继续执行同一批次中排在 ask_user 之后的剩余工具。
        return executeBatch(state, toolCallMessage, options, completedReceipts, location, receivedAt);
    }

    /** 恢复待答批次时，按暂停时记录的工具白名单过滤当前可用工具并校验剩余调用均仍合法。 */
    private ToolCallingChatOptions resumedOptions(List<String> names, List<AssistantMessage.ToolCall> calls) {
        // 缺少原始工具白名单时禁止盲目续跑。
        if (names == null) {
            throw new ToolScopeChangedException("待答批次缺少有效的原始工具范围");
        }
        // 从回复 Run 重新取上下文，只复用暂停时保存的工具名称范围。
        ToolCallingChatOptions options = options();
        List<ToolCallback> availableToolCallbacks = options.getToolCallbacks().stream()
                .filter(tool -> names.contains(tool.getToolDefinition().name())).toList();
        // 逐个检查剩余待执行工具是否仍存在于过滤后的回调清单中。
        for (AssistantMessage.ToolCall call : calls) {
            if (availableToolCallbacks.stream().noneMatch(tool -> tool.getToolDefinition().name().equals(call.name()))) {
                throw new ToolScopeChangedException("待答批次的工具范围已变化：" + call.name());
            }
        }
        // 返回收紧后的工具选项供剩余批次使用。
        return options.mutate().toolCallbacks(availableToolCallbacks).build();
    }

    /** 基于模型默认选项、当前 Agent 工具列表与运行上下文构建本次请求的工具调用选项。 */
    private ToolCallingChatOptions options() {
        ToolCallingChatOptions defaults = ModelRequest.toolOptions(agent.chatModel.getOptions());
        ToolCallingChatOptions.Builder<?> builder = defaults == null ? ToolCallingChatOptions.builder() : defaults.mutate();
        // 绑定工具回调清单，并写入固定的 Agent 名称与会话标识上下文。
        return builder.toolCallbacks(tools)
                .toolContext(toolContext).toolContext(AgentRunContext.AGENT_NAME, agent.agentName)
                .toolContext(AgentRunContext.SESSION_ID, sessionId).build();
    }

    /** 拦截器仅选择声明过的名称，定义和实现始终来自 Agent。 */
    private ToolCallingChatOptions limitTools(ToolCallingChatOptions options) {
        // 拦截器把选项置空时兜底构造空选项。
        if (options == null) options = ToolCallingChatOptions.builder().build();
        // 再次检查拦截器是否通过厂商扩展字段注入非法工具。
        ReactAgent.requireDeclaredProviderTools(options);
        // 建立当前 Agent 已声明工具的“名称 → 原始实现”映射表。
        Map<String, ToolCallback> declaredToolsByName = new LinkedHashMap<>();
        tools.forEach(tool -> declaredToolsByName.put(tool.getToolDefinition().name(), tool));
        // 从拦截器修改后的候选中只保留名称合法的工具，并强制替换回 Agent 持有的原始实现。
        List<ToolCallback> candidates = options.getToolCallbacks() == null ? List.of() : options.getToolCallbacks();
        List<ToolCallback> selected = candidates.stream().map(tool -> tool.getToolDefinition().name())
                .distinct().filter(declaredToolsByName::containsKey).map(declaredToolsByName::get).toList();
        // 合并初始工具上下文与拦截器补充的上下文，最后锁定 AGENT_NAME 和 SESSION_ID 不可被覆写。
        Map<String, Object> context = new LinkedHashMap<>(toolContext);
        if (options.getToolContext() != null) context.putAll(options.getToolContext());
        context.put(AgentRunContext.AGENT_NAME, agent.agentName);
        context.put(AgentRunContext.SESSION_ID, sessionId);
        return options.mutate().toolCallbacks(selected).toolContext(context).build();
    }

    /** 组装单批次工具执行的生命周期回调，同时推送 SSE 事件并持久化每条工具回执。 */
    private ToolCallLifecycle lifecycle(ToolBatchOrigin location) {
        List<ToolCallLifecycleListener> listeners = new ArrayList<>(agent.toolCallListeners);
        // 追加内置 SSE 监听器，把工具开始/完成/跳过事件实时发往前端。
        listeners.add(AgentRunSupport.sseToolListener(eventConsumer));
        // 绑定异常处理器和每条回执完成后的落库回调。
        return new ToolCallLifecycle(listeners, agent.toolExecutionExceptionProcessor,
                (receipt, duration) -> appendTool(location.originAssistantMessageSequence(), located(receipt, location), duration));
    }

    /** 记录工具批次所属的原始 Run 与助手调用消息序号，用于跨 Run 恢复时准确关联回执。 */
    private record ToolBatchOrigin(String originRunId, int originAssistantMessageSequence) {}

    /** ReAct 循环的退出结果：正常回答/暂停展示消息，或工作流交接信息。 */
    private record ReactLoopOutcome(AssistantMessage assistantMessage, ToolBatchOutcome.WorkflowHandoff workflowHandoff, int assistantMessageSequence, List<ToolResultPart> uncommittedReceipts) {
        /** 构造不涉及工作流交接的常规结果。 */
        ReactLoopOutcome(AssistantMessage reply) { this(reply, null, 0, List.of()); }
    }

    /** 核心 ReAct 迭代循环：交替执行“模型推理 → 校验工具 → 执行工具批次”，直到生成最终回答、暂停、交接或触达轮次上限。 */
    private ReactLoopOutcome doReact(AgentState state) {
        while (modelIteration < agent.maxModelIterations) {
            // 预构下一轮次的上下文供 beforeModel 钩子使用（如历史摘要压缩）。
            AgentRunContext iterationContext = baseContext.withModelIteration(modelIteration + 1);
            ToolCallingChatOptions options = options();
            // 正序执行所有 ModelHook.beforeModel。
            runHooks(agent.hooks, ModelHook.class, hook -> hook.beforeModel(state, options, iterationContext));
            // 记录实际产生响应的 ModelRequest，以便按其最终工具范围校验模型返回的工具调用。
            AtomicReference<ModelRequest> responseSourceRequest = new AtomicReference<>();
            Prompt prompt = new Prompt(ConversationTranscript.copyMessages(state.messages()), options);
            // 通过模型拦截器链发起流式推理并等待聚合结果。
            ChatResponse response = callModel(prompt, responseSourceRequest);
            // 校验模型响应完整有效，未被截断或过滤。
            AssistantMessage reply = requireAssistant(response);
            // 校验工具调用的 ID 与参数 JSON 合法。
            agent.toolBatchExecutor.validateToolCalls(reply);
            // 将本轮助手消息写入工作状态。
            state.appendMessage(reply);
            // 读取实际生效的请求选项与当前轮次上下文。
            ToolCallingChatOptions effectiveOptions = responseSourceRequest.get().getOptions();
            AgentRunContext completedContext = baseContext.withModelIteration(modelIteration);
            // 逆序执行所有 ModelHook.afterModel。
            runHooks(agent.afterHooks, ModelHook.class, hook -> hook.afterModel(state, completedContext));
            // Hook 可以替换助手消息；以最终消息和实际采用的模型请求重新校验整批。
            reply = latestAssistant(state);
            agent.toolBatchExecutor.validateToolCalls(reply);
            // 所有工具名必须在实际提供的列表中，否则在运行任何工具回调和写入工具回执前停止。
            requireAvailableTools(reply.getToolCalls(), effectiveOptions.getToolCallbacks());
            // 若模型没有请求任何工具调用，说明已产出最终回答，执行 afterAgent 并退出循环。
            if (!reply.hasToolCalls()) {
                runHooks(agent.afterHooks, AgentHook.class, hook -> hook.afterAgent(state, completedContext));
                return new ReactLoopOutcome(latestAssistant(state));
            }
            // 先保留调用方消息，后续每条回执按该消息序号与原调用 ID 配对。
            int messageSequence = appendAssistant(reply);
            // 推送本轮模型完成事件（此时带有工具调用前的伴随文本）。
            AgentRunSupport.publish(eventConsumer, AgentEventType.MODEL_COMPLETED, sessionId, modelIteration, reply.getText(), null, null);
            // 顺序执行本批工具调用；若触发暂停或工作流交接则立即返回，否则进入下一轮模型推理。
            ReactLoopOutcome paused = executeBatch(state, reply, effectiveOptions, new ArrayList<>(), new ToolBatchOrigin(runId, messageSequence), null);
            if (paused != null) return paused;
        }
        // 超出 maxModelIterations 仍未结束，返回 null 交由外层按迭代上限收尾。
        return null;
    }

    /** 执行一个助手消息中的剩余工具调用，并根据批次结果回写消息、进入待答暂停或触发工作流交接。 */
    private ReactLoopOutcome executeBatch(AgentState state, AssistantMessage toolCallMessage, ToolCallingChatOptions options,
            List<ToolResultPart> completedReceipts, ToolBatchOrigin location, String receivedAt) {
        List<AssistantMessage.ToolCall> calls = toolCallMessage.getToolCalls();
        // 初次执行前序为空；恢复时前序已包含用户答复，所以这里只执行后缀。
        List<AssistantMessage.ToolCall> remainingToolCalls = calls.subList(completedReceipts.size(), calls.size());
        // 建立“工具名 → 工具实现”查找表。
        Map<String, ToolCallback> availableToolsByName = new LinkedHashMap<>();
        for (ToolCallback tool : options.getToolCallbacks()) {
            availableToolsByName.put(tool.getToolDefinition().name(), tool);
        }
        // 合并基础工具上下文与本轮拦截器补充的上下文。
        Map<String, Object> mergedContext = new LinkedHashMap<>(toolContext);
        if (options.getToolContext() != null) {
            mergedContext.putAll(options.getToolContext());
        }
        // 构造绑定当前轮次与原助手消息序号的批次上下文。
        AgentRunContext batchContext = new AgentRunContext(
                sessionId, runId, agent.agentName, modelIteration, location.originAssistantMessageSequence(), mergedContext);
        // 委托无状态的 ToolBatchExecutor 串行执行工具批次。
        ToolBatchOutcome outcome = agent.toolBatchExecutor.executeBatch(
                remainingToolCalls, availableToolsByName, agent.toolInterceptors, batchContext, state, lifecycle(location));
        // 分支 1：本批全部工具执行完毕，合并回执并紧跟原调用消息插入工作状态，返回 null 继续下一轮推理。
        if (outcome instanceof ToolBatchOutcome.Completed completed) {
            completedReceipts.addAll(completed.completedReceipts());
            insertReceipts(state, toolCallMessage, ToolResponseMessage.builder().results(completedReceipts)
                    .metadata(receivedAt == null ? Map.of() : Map.of("receivedAt", receivedAt)).build());
            return null;
        }
        // 分支 2：命中 ask_user，保存已完成的前序回执并挂起等待用户回答。
        if (outcome instanceof ToolBatchOutcome.AwaitingUserInput needUserInput) {
            completedReceipts.addAll(needUserInput.completedReceipts());
            return pause(state, toolCallMessage, options, completedReceipts, needUserInput.pendingQuestion(), location);
        }
        // 分支 3：命中 startWorkFlow，准备把当前 Run 交接给目标工作流。
        ToolBatchOutcome.WorkflowHandoff startWorkflow = (ToolBatchOutcome.WorkflowHandoff) outcome;
        completedReceipts.addAll(startWorkflow.completedReceipts());
        // 这些是待提交的启动与未执行回执，由工作流绑定时一起写入。
        List<ToolResultPart> uncommittedReceipts = new ArrayList<>();
        uncommittedReceipts.add(ConversationTranscript.toolResult(startWorkflow.call(), "工作流已启动"));
        // 同一批次中排在 startWorkFlow 之后的其余工具不再执行，标记为已跳过。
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

    /** 构造待答断点并挂起当前循环；顶层聊天会将提问文本渲染为可见回复，同时保留内部完整调用批次供恢复。 */
    private ReactLoopOutcome pause(AgentState state, AssistantMessage toolCallMessage, ToolCallingChatOptions options,
            List<ToolResultPart> completedReceipts, PendingQuestion question, ToolBatchOrigin location) {
        // 断点只保存恢复所需的前序回执、工具名称和原调用位置，不保存原 Run 的 ToolContext。
        List<String> allowedToolNames = options.getToolCallbacks().stream().map(tool -> tool.getToolDefinition().name()).toList();
        state.setPendingToolBatch(new PendingToolBatch(question, completedReceipts, allowedToolNames, location.originRunId(), location.originAssistantMessageSequence()));
        // 备份包含原始 toolCallMessage 的内部消息列表。
        List<Message> suspendedMessages = state.messages();
        // 普通聊天对外展示问题文本；内部则保留原调用批次供回复后恢复。
        AssistantMessage visibleAssistantMessage = toolCallMessage;
        if (!workflowNodeExecution) {
            List<Message> displayMessages = new ArrayList<>(state.messages());
            // 将模型已说的前言（如有）与 ask_user 的问题文本拼成面向用户的展示消息。
            String questionText = toolCallMessage.getText().isBlank() ? question.questionText() : toolCallMessage.getText() + "\n" + question.questionText();
            displayMessages.set(displayMessages.lastIndexOf(toolCallMessage), new AssistantMessage(questionText));
            state.replaceMessages(displayMessages);
            // 允许 afterAgent 钩子基于对外展示消息做后处理。
            runHooks(agent.afterHooks, AgentHook.class, hook -> hook.afterAgent(state, baseContext.withModelIteration(modelIteration)));
            visibleAssistantMessage = latestAssistant(state);
        }
        // 把内部等待快照放回工作状态，不能用展示文本代替待恢复的调用。
        state.replaceMessages(suspendedMessages);
        return new ReactLoopOutcome(visibleAssistantMessage);
    }

    /** 当回执在恢复 Run 中产生时，附加原调用所在 Run 的标识属性，便于历史还原配对。 */
    private ToolResultPart located(ToolResultPart receipt, ToolBatchOrigin location) {
        // 只有跨 Run 的回执需要显式标记来源，本 Run 回执沿用原有配对方式。
        if (runId.equals(location.originRunId())) return receipt;
        Map<String, String> attributes = new LinkedHashMap<>(receipt.attributes());
        attributes.put(ConversationTranscript.TOOL_ORIGIN_RUN, location.originRunId());
        return receipt.withAttributes(attributes);
    }

    /** 将完整的工具批次响应消息插入到对应助手调用消息的正后方。 */
    private void insertReceipts(AgentState state, AssistantMessage toolCallMessage, ToolResponseMessage receipts) {
        List<Message> updated = new ArrayList<>(state.messages());
        // 完整工具响应紧跟原调用消息，不能将未完成批次提交给模型。
        updated.add(updated.lastIndexOf(toolCallMessage) + 1, receipts);
        state.replaceMessages(updated);
    }

    /** 校验模型请求的每个工具名都存在于本轮实际提供给模型的工具回调中。 */
    private static void requireAvailableTools(List<AssistantMessage.ToolCall> calls, List<ToolCallback> availableToolCallbacks) {
        for (AssistantMessage.ToolCall call : calls) {
            Assert.isTrue(availableToolCallbacks.stream().anyMatch(t -> t.getToolDefinition().name().equals(call.name())),
                    () -> "工具批次包含未提供的工具：" + call.name());
        }
    }

    /** 顶层聊天耗尽最大轮次时写入 ITERATION_LIMIT 终态并通知前端。 */
    private void finishAtIterationLimit() {
        finishIncomplete(ConversationRunStatus.ITERATION_LIMIT, ReactIterationLimitException.ITERATION_LIMIT_MESSAGE);
        AgentRunSupport.publish(eventConsumer, AgentEventType.COMPLETED, sessionId, modelIteration, null, null,
                AgentTerminalStatus.ITERATION_LIMIT);
    }

    /** 通过模型拦截器链发起一次流式模型调用，并追踪最终采纳响应对应的请求选项。 */
    private ChatResponse callModel(Prompt prompt, AtomicReference<ModelRequest> responseSourceRequest) {
        // 递增本循环模型轮次，若在工作流节点内则同步递增整次 Run 的全局轮次。
        AgentRunContext callContext = baseContext.withModelIteration(++modelIteration);
        if (workflowNodeExecution) runModelIteration.incrementAndGet();
        // 将 Prompt 拆分为系统规则与会话消息，构造给拦截器链的 ModelRequest。
        ModelRequest request = ModelRequest.fromPrompt(prompt, callContext);
        responseSourceRequest.set(request);
        // 记录所有真正发生订阅的模型请求，用于多路/重试拦截器场景下反查最终生效的请求。
        Map<String, ModelRequest> subscribedRequestsById = new ConcurrentHashMap<>();
        // 记录已接纳的响应来源请求，防止单次输出混拼不同工具权限的响应流。
        AtomicReference<ModelRequest> acceptedResponseRequest = new AtomicReference<>();
        // 推送模型开始推理事件。
        AgentRunSupport.publish(eventConsumer, AgentEventType.MODEL_STARTED, sessionId, modelIteration, null, null, null);
        // 组装模型拦截器链，最内层负责收紧工具范围、转换摘要消息并调用底层 ChatModel.stream。
        ModelCallHandler handler = InterceptorChain.chainModelInterceptors(agent.modelInterceptors, intercepted -> {
            ModelRequest effectiveRequest = ModelRequest.builder(intercepted)
                    .options(limitTools(intercepted.getOptions())).build();
            String requestId = UUID.randomUUID().toString();
            // 只登记真正订阅的模型请求，未采用的备选请求不决定工具权限。
            Flux<ChatResponse> source = Flux.defer(() -> {
                subscribedRequestsById.put(requestId, effectiveRequest);
                return agent.chatModel.stream(ConversationSummarySupport.forInference(effectiveRequest.toPrompt()));
            });
            // 在每个响应分片上打上请求 ID 标记。
            return source.map(chunk ->
                    ChatResponse.builder().from(chunk).metadata(MODEL_REQUEST_ID, requestId).build());
        });
        // 订阅流式响应，逐片核对来源请求并聚合为完整的 ChatResponse。
        return streamModel(handler.call(request), chunk -> {
            String requestId = chunk.getMetadata().get(MODEL_REQUEST_ID);
            ModelRequest selected;
            if (requestId != null) {
                selected = subscribedRequestsById.get(requestId);
                Assert.state(selected != null, "模型响应没有对应的请求");
            } else {
                // 若自定义拦截器构造了不带标记的响应，仅在至多发起过一次订阅时允许回退推断。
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

    /** 按传入顺序执行指定类型的全部 Hook 回调。 */
    private <T extends Hook> void runHooks(List<Hook> orderedHooks, Class<T> hookType, Consumer<T> callback) {
        for (Hook hook : orderedHooks) {
            if (hookType.isInstance(hook)) {
                callback.accept(hookType.cast(hook));
            }
        }
    }

    /** 从工作状态末尾向前查找最新的一条助手消息。 */
    private AssistantMessage latestAssistant(AgentState state) {
        List<Message> messages = state.messages();
        for (int index = messages.size() - 1; index >= 0; index--) {
            if (messages.get(index) instanceof AssistantMessage assistant) return assistant;
        }
        throw new IllegalStateException("Hook 更新后的状态缺少助手消息");
    }

    /** 异常退出时尽力将失败终态写入存储，避免二次异常掩盖原始错误。 */
    private void finishAbnormally(ConversationRunStatus status, String note) {
        try {
            finishIncomplete(status, note);
        } catch (RuntimeException failure) {
            // DB 失联时不能假报成功；未提交的 Run 由后续冷启动标记中断。
            AgentRunSupport.logFailure(failure);
        }
    }

    /** 消费模型流式输出：过滤思考文本、实时推送正文增量，并等待聚合出完整响应。 */
    private ChatResponse streamModel(Flux<ChatResponse> source, Consumer<ChatResponse> acceptRequest) {
        AtomicReference<ChatResponse> aggregatedResponse = new AtomicReference<>();
        // 先确定响应的请求来源，再区分可见正文和供应商的思考输出。
        Flux<ChatResponse> visibleAssistantMessage = source.doOnNext(acceptRequest).map(this::separateLegacyReasoning);
        Flux<ChatResponse> chunks = visibleAssistantMessage.doOnNext(chunk -> {
            if (chunk.getResult() == null) {
                return;
            }
            AssistantMessage output = chunk.getResult().getOutput();
            // 跳过带有旧版思考标记的分片，不向用户推送内部推理过程。
            if (Boolean.TRUE.equals(output.getMetadata().get("isThought"))) {
                return;
            }
            // 提取所有可见文本增量分片并立即发布到前端事件流。
            for (MessagePart part : output.getParts()) {
                if (part instanceof TextPart text && !text.text().isEmpty()
                        && (StreamingParts.partIndex(part) == null || StreamingParts.isPartial(part))) {
                    publishText(text.text());
                }
            }
        });
        // 正文可以先发，工具执行要等模型流聚合出完整调用（单次推理超时上限 2 分钟）。
        new MessageAggregator().aggregate(chunks, aggregatedResponse::set).blockLast(Duration.ofMinutes(2));
        return aggregatedResponse.get();
    }

    /** 缓存并对外推送单个正文文本增量分片。 */
    private void publishText(String text) {
        if (text.isEmpty()) return;
        pendingAssistantText.append(text);
        AgentRunSupport.publish(eventConsumer, AgentEventType.TEXT_DELTA, sessionId, modelIteration, text, null, null);
    }

    /** 将使用旧版 metadata.isThought 标记的思考分片转换为标准 ReasoningPart，避免混入公开正文。 */
    private ChatResponse separateLegacyReasoning(ChatResponse response) {
        if (response.getResult() == null) {
            return response;
        }
        Generation generation = response.getResult();
        AssistantMessage output = generation.getOutput();
        // 非思考分片原样透传。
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

    /** 校验聚合后的模型响应包含有效的助手输出，且未因长度截断或安全策略被过滤。 */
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

    /** 将包含工具调用的助手消息落库并推进消息序号，同时清空已落库的增量正文缓存。 */
    private int appendAssistant(AssistantMessage message) {
        int assistantMessageSequence = nextMessageSequence.get();
        agent.conversationStore.appendAssistant(identity, runId, assistantMessageSequence,
                workflowNodeExecution ? runModelIteration.get() : modelIteration, message);
        nextMessageSequence.incrementAndGet();
        pendingAssistantText.setLength(0);
        return assistantMessageSequence;
    }

    /** 将单条工具回执落库；在线程被中断时临时清除中断标记以保证回执落盘，结束后恢复中断状态。 */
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

    /** 将未正常完成的 Run（失败或超轮次）连同已流出的部分正文写入终态。 */
    private void finishIncomplete(ConversationRunStatus status, String note) {
        // 同样在中断状态下先完成终态落库，再恢复线程中断标记。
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
