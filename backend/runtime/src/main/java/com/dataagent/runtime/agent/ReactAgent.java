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
import com.dataagent.runtime.workflow.NodeContext;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import lombok.Setter;
import lombok.experimental.Accessors;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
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

    /** 声明和执行工具，管理整批工具回执的生命周期。 */
    final AgentToolCallingManager agentToolCallingManager;

    /** 一次用户提问允许的最大模型调用次数。 */
    final int maxIterations;

    /** 跨提问复用的会话存储，负责登记运行并提交消息和终态。 */
    final Saver saver;

    private boolean admitted;
    private final Set<String> nodeTools;
    private final Function<Map<String, Object>, String> nodeInput;
    private final BiConsumer<Map<String, Object>, String> nodeOutput;

    private ReactAgent(Builder builder) {
        Assert.hasText(builder.name, "Agent 名称不能为空");
        Assert.notNull(builder.model, "必须提供 ChatModel");
        Assert.notNull(builder.saver, "必须提供对话存储");
        this.saver = builder.saver;
        this.name = builder.name;
        this.nodeTools = Set.copyOf(builder.nodeTools);
        this.nodeInput = builder.nodeInput;
        this.nodeOutput = builder.nodeOutput;
        this.model = builder.model;
        this.hooks = builder.hooks.stream().sorted(Comparator.comparingInt(Hook::getOrder)).toList();
        this.afterHooks = new ArrayList<>(hooks);
        Collections.reverse(afterHooks);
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
                        events::tryEmitNext, name, null);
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
        Assert.state(nodeInput != null && nodeOutput != null, "请为 ReAct 节点配置输入和输出");
        return ctx -> {
            Map<String, Object> data = ctx.data();
            String result = ctx.runReact(this, name, nodeInput.apply(data), systemPrompt, nodeTools);
            nodeOutput.accept(data, result);
        };
    }

    public NodeContext.ReactRunner nodeRunner(AccountIdentity identity, String sessionId, String runId,
            Map<String, Object> toolContext, Consumer<AgentEvent> events) {
        return (frame, pending, answer, input, instructions, tools) -> {
            ReactLoop loop = new ReactLoop(this, identity, sessionId, runId, toolContext, events, frame.agentName(), tools);
            return loop.run(frame, pending, answer, input, instructions);
        };
    }

    public record RegisteredWorkflow(String description, Handoff handoff) {}

    @FunctionalInterface
    public interface Handoff {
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

        private Set<String> nodeTools = Set.of();
        private Function<Map<String, Object>, String> nodeInput;
        private BiConsumer<Map<String, Object>, String> nodeOutput;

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
