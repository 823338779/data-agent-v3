package com.datagent.agent;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.HookPosition;
import com.alibaba.cloud.ai.graph.agent.hook.HookPositions;
import com.alibaba.cloud.ai.graph.agent.hook.JumpTo;
import com.alibaba.cloud.ai.graph.agent.hook.messages.AgentCommand;
import com.alibaba.cloud.ai.graph.agent.hook.messages.MessagesModelHook;
import com.alibaba.cloud.ai.graph.agent.hook.skills.SkillsAgentHook;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelInterceptor;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallResponse;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolInterceptor;
import com.alibaba.cloud.ai.graph.streaming.RunEvent;
import com.alibaba.cloud.ai.graph.streaming.StreamOptions;
import com.datagent.persistence.SessionMessage;
import com.datagent.tool.ToolInvocation;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.responses.OpenAiResponsesMetadata;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.resolution.StaticToolCallbackResolver;
import tools.jackson.databind.json.JsonMapper;

/**
 * 每次运行创建独立的 ReAct 图，由图在模型节点与工具节点之间路由。
 * @param skills 当前模式可加载的技能及其原生回调
 * @param tools 本次运行已授权的业务工具回调
 */
record ReactConversation(SkillsAgentHook skills, List<ToolCallback> tools) {
    private static final String AGENT_NAME = "data_agent", REPLY_HOOK = "record_reply";
    private static final String COMPLETED = "completed";
    private static final String ERROR = "error", MESSAGES = "messages", INPUT = "input";
    /** 订阅运行、模型正文和真实工具事件，并保留工具开始事件的原始参数。 */
    private static final StreamOptions EVENTS = new StreamOptions(
            Set.of(RunEvent.Channel.LIFECYCLE, RunEvent.Channel.MESSAGES, RunEvent.Channel.TOOLS),
            false, false, true, StreamOptions.defaults().bufferCapacity(), StreamOptions.defaults().candidateByteBudget());
    private static final String SKILL_ERROR = "Error:", SKILL_READ_ERROR = "Error reading skill file:";
    /** 检查模型生成的工具参数，并还原技能回调返回的 JSON 字符串。 */
    private static final JsonMapper JSON = JsonMapper.builder().build();

    abstract static class Turn extends ModelInterceptor {
        @Override public String getName() { return REPLY_HOOK; }
        abstract void textDelta(String text);
        abstract boolean afterModel(AssistantMessage reply);
        abstract SessionMessage invokeTool(ToolDefinition definition, SessionMessage.ToolCall call, Function<ToolInvocation, String> nativeCall);
        abstract void nativeToolStarted(SessionMessage.ToolCall call);
        abstract void nativeToolFinished(SessionMessage.ToolCall call, SessionMessage receipt);
    }

    String run(ChatModel model, String threadId, String system, String question, Turn turn) {
        // 技能钩子和业务回调一起进入框架的模型请求和工具节点，工具按模型要求的次序执行。
        // 拦截器使用 Spring AI 解析本次公开的业务定义，实际执行交给框架工具节点。
        StaticToolCallbackResolver business = new StaticToolCallbackResolver(tools);
        ReactAgent agent = ReactAgent.builder().name(AGENT_NAME).model(model).systemPrompt(system)
                .hooks(skills, new ReplyHook(turn)).tools(tools).interceptors(observeTool(turn, business))
                .toolExecutionExceptionProcessor(failure -> { throw failure; })
                .parallelToolExecution(false).enableLogging(false).build();
        Map<String, Object> input = Map.of(MESSAGES, List.of(new UserMessage(question)), INPUT, question);
        RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();

        // 正文随模型增量交付，最终快照取自同一次图订阅的根状态。
        RunEvent terminal = agent.streamEvents(input, config, EVENTS)
                .doOnNext(event -> {
                    if (event.data() instanceof RunEvent.ModelDelta delta && delta.text() != null) {
                        turn.textDelta(delta.text());
                    } else if (event.type() == RunEvent.Type.TOOL_STARTED && event.data() instanceof RunEvent.Tool tool
                            && business.resolve(tool.name()) == null) {
                        turn.nativeToolStarted(new SessionMessage.ToolCall(tool.toolCallId(), tool.name(), (String) tool.value()));
                    }
                })
                .blockLast();
        if (terminal != null && terminal.type() == RunEvent.Type.RUN_COMPLETED
                && terminal.data() instanceof RunEvent.State state
                && state.values().get(MESSAGES) instanceof List<?> messages
                && messages.getLast() instanceof AssistantMessage answer && !answer.hasToolCalls()) {
            return answer.getText();
        }
        if (terminal != null && terminal.data() instanceof RunEvent.Failure failure) {
            throw new IllegalStateException(failure.message());
        }
        throw new IllegalStateException("对话图未生成最终答复");
    }

    @HookPositions(HookPosition.AFTER_MODEL)
    private static final class ReplyHook extends MessagesModelHook {
        /** 工具执行前记录请求，空答时沿用本轮的模型重试预算。 */
        private final Turn turn;

        ReplyHook(Turn turn) { this.turn = turn; }

        /** 在技能钩子加入目录之后估算完整的请求，并绑定本轮记忆。 */
        @Override public List<ModelInterceptor> getModelInterceptors() {
            return List.of(turn);
        }

        @Override public String getName() { return REPLY_HOOK; }
        @Override public List<JumpTo> canJumpTo() { return List.of(JumpTo.model); }

        @Override public AgentCommand afterModel(List<org.springframework.ai.chat.messages.Message> messages,
                                                RunnableConfig config) {
            // 工具批次在分派之前写入一次，后续工具结果引用相同的助手消息位置。
            AssistantMessage reply = (AssistantMessage) messages.getLast();
            // 整批通过检查后才允许工具节点分派，避免执行部分生成的调用。
            Set<String> ids = new HashSet<>();
            for (var part : reply.getParts()) {
                if (!(part instanceof ToolCallPart tool)) continue;
                var call = tool.toolCall();
                if (call.id().isBlank() || !ids.add(call.id()) || call.name().isBlank()
                        || !COMPLETED.equals(tool.attributes().getOrDefault(OpenAiResponsesMetadata.ITEM_STATUS_ATTRIBUTE, COMPLETED))
                        || call.arguments().isBlank() || !JSON.readTree(call.arguments()).isObject()) {
                    throw new IllegalStateException("模型工具调用不完整或调用 ID 重复");
                }
            }
            if (turn.afterModel(reply)) return new AgentCommand(JumpTo.model, null);
            return new AgentCommand(null);
        }
    }

    private static ToolInterceptor observeTool(Turn turn, StaticToolCallbackResolver business) {
        return new ToolInterceptor() {
            @Override public String getName() { return AGENT_NAME; }

            @Override public ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler) {
                SessionMessage.ToolCall call = new SessionMessage.ToolCall(request.getToolCallId(), request.getToolName(), request.getArguments());
                ToolCallback callback = business.resolve(call.name());
                if (callback != null) {
                    // 在原生工具处理器的调用范围内绑定本次事务、权限和原始调用 ID。
                    SessionMessage receipt = turn.invokeTool(callback.getToolDefinition(), call, invocation -> {
                        Map<String, Object> context = new HashMap<>(request.getContext());
                        context.put(ToolInvocation.KEY, invocation);
                        ToolCallResponse response = handler.call(ToolCallRequest.builder(request).context(context).build());
                        if (response.isError()) throw new IllegalStateException(response.getResult());
                        return response.getResult();
                    });
                    return frameworkReceipt(call, receipt);
                }
                // 框架处理技能和未解析的工具名。产品侧记录实际回执，供后续模型输入和回放使用。
                ToolCallResponse response = handler.call(request);
                String text = response.getResult();
                if (!text.isEmpty() && text.charAt(0) == '"') text = JSON.readValue(text, String.class);
                boolean success = !response.isError() && !text.startsWith(SKILL_ERROR) && !text.startsWith(SKILL_READ_ERROR);
                SessionMessage receipt = SessionMessage.result(call, text, success);
                turn.nativeToolFinished(call, receipt);
                return frameworkReceipt(call, receipt);
            }
        };
    }

    private static ToolCallResponse frameworkReceipt(SessionMessage.ToolCall call, SessionMessage result) {
        // 失败保留原文（业务回执可能是 JSON），将成功标志独立放在图的 ToolResultPart 上。
        return ToolCallResponse.builder().toolCallId(call.id()).toolName(call.name()).content(result.content())
                .status(Boolean.TRUE.equals(result.success()) ? ToolCallResponse.SUCCESS_STATUS : ERROR).build();
    }

}
