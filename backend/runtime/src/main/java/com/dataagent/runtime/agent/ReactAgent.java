package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.model.persistence.CheckpointState;
import java.time.Instant;
import com.dataagent.runtime.hook.Hook;
import com.dataagent.runtime.interceptor.*;
import com.dataagent.runtime.persistence.Saver;
import com.dataagent.runtime.toolexecutor.AgentToolCallingManager;
import com.dataagent.runtime.toolexecutor.ToolCallLifecycleListener;
import com.dataagent.runtime.workflow.NodeContext;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import lombok.Setter;
import lombok.experimental.Accessors;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.ai.tool.execution.ToolExecutionExceptionProcessor;
import org.springframework.ai.tool.support.ToolUtils;
import org.springframework.util.Assert;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

/**
 * 每个实例受理一次用户提问，在本轮内循环调用模型和工具。
 * 同一会话串行执行；不同会话可并发，因此传入的模型和工具也应支持并发使用。
 */
public final class ReactAgent {

    /** 构建器未指定限制时，单次提问允许的模型调用次数。 */
    private static final int DEFAULT_MAX_ITERATIONS = 100;

    /** 工具上下文使用的默认 Agent 名称。 */
    private static final String DEFAULT_NAME = "react_agent";

    /** 没有显式配置时随每次模型请求发送的系统指令。 */
    private static final String DEFAULT_SYSTEM_PROMPT = "你是一个能够使用工具完成任务的助手。根据工具结果回答，信息不足时说明限制。";

    /** 传给工具上下文的 Agent 名称。 */
    final String name;

    /** 负责本轮推理和流式输出的模型客户端。 */
    final ChatModel model;

    /** before 正序执行，after 逆序执行；同优先级保持声明顺序。 */
    final List<Hook> hooks;
    final List<Hook> afterHooks;

    /** 环绕模型请求和响应；临时请求增强不回写工作消息。 */
    final List<ModelInterceptor> modelInterceptors;

    final List<ToolInterceptor> toolInterceptors;

    final List<StreamingModelInterceptor> streamingInterceptors;

    final List<UnaryOperator<AssistantMessage>> streamingOutputFilters;

    /** 每次调用模型时放在历史记录之前的系统指令。 */
    final String systemPrompt;
    private final String instruction;
    private final String outputKey;

    /** 无状态的工具批次执行器。 */
    final AgentToolCallingManager agentToolCallingManager;

    final List<ToolCallback> tools;
    final List<ToolCallLifecycleListener> toolCallListeners;
    final ToolExecutionExceptionProcessor toolExecutionExceptionProcessor;

    /** 一次用户提问允许的最大模型调用次数。 */
    final int maxIterations;

    /** 跨提问复用的会话存储，负责登记运行并提交消息和终态。 */
    final Saver saver;

    /** 标记本实例是否已受理聊天请求；受理后不重置，仅限制聊天入口复用，节点执行不检查。 */
    private boolean admitted;

    private ReactAgent(Builder builder) {
        Assert.hasText(builder.name, "Agent 名称不能为空");
        Assert.notNull(builder.model, "必须提供 ChatModel");
        requireDeclaredProviderTools(builder.model.getOptions());
        if (builder.model.getOptions() instanceof ToolCallingChatOptions options) {
            // Spring AI 会在请求清单为空时回退到模型默认工具，声明必须只有一个来源。
            Assert.isTrue(options.getToolCallbacks() == null || options.getToolCallbacks().isEmpty(),
                    "工具必须通过 ReactAgent.Builder.tools 声明，不能配置在模型默认选项中");
        }
        Assert.notNull(builder.saver, "必须提供对话存储");
        this.saver = builder.saver;
        this.name = builder.name;
        this.tools = List.copyOf(builder.tools);
        for (ToolCallback tool : tools) {
            String toolName = tool.getToolDefinition().name();
            Assert.hasText(toolName, "工具名称不能为空");
            Assert.isTrue(!tool.getToolMetadata().returnDirect(), "当前版本不支持 returnDirect 工具：" + toolName);
        }
        List<String> duplicates = ToolUtils.getDuplicateToolNames(tools);
        Assert.isTrue(duplicates.isEmpty(), () -> "工具名称重复：" + String.join(", ", duplicates));
        this.toolCallListeners = List.copyOf(builder.toolCallListeners);
        this.toolExecutionExceptionProcessor = builder.toolExecutionExceptionProcessor;
        this.model = builder.model;
        this.hooks = builder.hooks.stream().sorted(Comparator.comparingInt(Hook::getOrder)).toList();
        this.afterHooks = new ArrayList<>(hooks);
        Collections.reverse(afterHooks);
        this.modelInterceptors = mergeInterceptors(builder, ModelInterceptor.class, Hook::getModelInterceptors);
        this.toolInterceptors = mergeInterceptors(builder, ToolInterceptor.class, Hook::getToolInterceptors);
        this.streamingInterceptors = List.copyOf(builder.streamingInterceptors);
        this.streamingOutputFilters = builder.hooks.stream().flatMap(hook -> hook.getStreamingOutputFilters().stream()).toList();
        this.systemPrompt = builder.systemPrompt;
        this.instruction = builder.instruction;
        this.outputKey = builder.outputKey;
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

    public synchronized Flux<AgentEvent> stream(AccountIdentity identity, String input, String sessionId,
            Map<String, Object> toolContext, QuestionReply feedback, Consumer<Runnable> afterAdmission) {
        validateAdmission(input, sessionId);
        RunStartContext start = saver.begin(identity, sessionId, new UserMessage(input), feedback);
        return streamAdmitted(identity, input, sessionId, toolContext, feedback, start, afterAdmission, Map.of());
    }

    public synchronized Flux<AgentEvent> streamAdmitted(AccountIdentity identity, String input, String sessionId,
            Map<String, Object> toolContext, QuestionReply feedback, RunStartContext start,
            Consumer<Runnable> afterAdmission, Map<String, RegisteredWorkflow> workflows) {
        validateAdmission(input, sessionId);
        admitted = true;
        Instant receivedAt = Instant.now();
        Sinks.Many<AgentEvent> events = Sinks.many().unicast().onBackpressureBuffer();
        afterAdmission.accept(() -> Schedulers.boundedElastic().schedule(() -> {
            try {
                ReactLoop loop = new ReactLoop(this, identity, sessionId, start.getRunId(), toolContext,
                        events::tryEmitNext, name, false);
                loop.chat(input, feedback, start, receivedAt, workflows);
            } finally {
                events.tryEmitComplete();
            }
        }));
        return events.asFlux();
    }

    private void validateAdmission(String input, String sessionId) {
        Assert.hasText(input, "用户输入不能为空");
        Assert.hasText(sessionId, "会话标识不能为空");
        Assert.state(!admitted, "每个 ReactAgent 只能受理一次提问");
    }

    /** 图内执行沿用当前 Run，只有模型完成回答后才更新节点输出。 */
    public Consumer<NodeContext> asNode() {
        Assert.hasText(instruction, "工作流 Agent 必须配置 instruction");
        Assert.hasText(outputKey, "工作流 Agent 必须配置 outputKey");
        return state -> state.runReact(this, name, systemPrompt, instruction, outputKey);
    }

    public NodeContext.ReactRunner nodeRunner(AccountIdentity identity, String sessionId, String runId,
            Map<String, Object> toolContext, Consumer<AgentEvent> events) {
        return (frame, pending, answer, input, instructions) -> {
            ReactLoop loop = new ReactLoop(this, identity, sessionId, runId, toolContext, events, frame.agentName(), true);
            return loop.run(frame, pending, answer, input, instructions);
        };
    }

    /** 支持的供应商只能接收 Builder 声明的回调，不能另开服务端工具入口。 */
    static void requireDeclaredProviderTools(ChatOptions options) {
        Map<String, Object> extra = null;
        if (options instanceof OpenAiResponsesChatOptions responses) {
            Assert.isTrue(responses.getHostedTools() == null || responses.getHostedTools().isEmpty(),
                    "工具必须通过 ReactAgent.Builder.tools 声明，不支持 hostedTools");
            extra = responses.getExtraBody();
        } else if (options instanceof OpenAiChatOptions chat) {
            extra = chat.getExtraBody();
        }
        if (extra != null) {
            for (String field : List.of("tools", "functions", "web_search_options", "plugins")) {
                Assert.isTrue(!extra.containsKey(field), "工具必须通过 ReactAgent.Builder.tools 声明，不能使用 extraBody." + field);
            }
        }
    }

    public record RegisteredWorkflow(String description, WorkflowStarter starter) {}

    @FunctionalInterface
    public interface WorkflowStarter {
        void start(String confirmedRequest, Consumer<AgentEvent> events, int nextSequence, int iteration, CheckpointState admittedState);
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

        /** 应用于新建 Agent 的系统指令。 */
        private String systemPrompt = DEFAULT_SYSTEM_PROMPT;

        /** 工作流节点的用户消息模板，可通过 {key} 引用业务字段。 */
        private String instruction;

        /** 工作流节点完成后保存回答的业务字段。 */
        private String outputKey;

        private List<ToolCallback> tools = List.of();
        private List<ToolCallLifecycleListener> toolCallListeners = List.of();
        private ToolExecutionExceptionProcessor toolExecutionExceptionProcessor =
                DefaultToolExecutionExceptionProcessor.builder().alwaysThrow(false).build();

        /** 可跨 Agent 复用，不携带工具和监听器配置。 */
        private AgentToolCallingManager agentToolCallingManager = new AgentToolCallingManager();

        /** 新建 Agent 在单次提问中允许的模型调用次数。 */
        private int maxIterations = DEFAULT_MAX_ITERATIONS;

        public Builder() {}

        /** 替换完整工具清单，节点不会继承此前配置的其他工具。 */
        public Builder tools(ToolCallback... tools) { return tools(List.of(tools)); }

        public Builder tools(List<? extends ToolCallback> tools) {
            this.tools = List.copyOf(tools);
            return this;
        }

        public Builder toolCallListeners(ToolCallLifecycleListener... listeners) {
            return toolCallListeners(List.of(listeners));
        }

        public Builder toolCallListeners(List<? extends ToolCallLifecycleListener> listeners) {
            this.toolCallListeners = List.copyOf(listeners);
            return this;
        }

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
