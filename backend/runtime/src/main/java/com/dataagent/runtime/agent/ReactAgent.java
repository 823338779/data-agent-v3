package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.model.persistence.CheckpointState;
import java.time.Instant;
import com.dataagent.runtime.hook.Hook;
import com.dataagent.runtime.interceptor.*;
import com.dataagent.runtime.persistence.ConversationStore;
import com.dataagent.runtime.toolexecutor.ToolBatchExecutor;
import com.dataagent.runtime.toolexecutor.ToolCallLifecycleListener;
import com.dataagent.runtime.workflow.WorkflowNodeContext;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.Setter;
import lombok.experimental.Accessors;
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
    private static final int DEFAULT_MAX_MODEL_ITERATIONS = 100;

    /** 工具上下文使用的默认 Agent 名称。 */
    private static final String DEFAULT_AGENT_NAME = "react_agent";

    /** 没有显式配置时随每次模型请求发送的系统指令。 */
    private static final String DEFAULT_SYSTEM_PROMPT = "你是一个能够使用工具完成任务的助手。根据工具结果回答，信息不足时说明限制。";

    /** 工作流节点和工具上下文使用的 Agent 名称。 */
    final String agentName;

    /** 负责本轮推理和流式输出的模型客户端。 */
    final ChatModel chatModel;

    /** before 正序执行，after 逆序执行；同优先级保持声明顺序。 */
    final List<Hook> hooks;
    /** 逆序排列的 Hook 列表，用于 afterModel 与 afterAgent 回调。 */
    final List<Hook> afterHooks;

    /** 环绕模型请求和响应；临时请求增强不回写工作消息。 */
    final List<ModelInterceptor> modelInterceptors;

    /** 环绕单个工具调用的拦截器链。 */
    final List<ToolInterceptor> toolInterceptors;

    /** 每次调用模型时放在历史记录之前的系统指令。 */
    final String systemPrompt;
    /** 作为工作流节点执行时的用户消息模板，支持 {key} 占位符替换。 */
    private final String nodeInstructionTemplate;
    /** 工作流节点完成后将模型最终回答写入业务数据的键名。 */
    private final String outputDataKey;

    /** 无状态的工具批次执行器。 */
    final ToolBatchExecutor toolBatchExecutor;

    /** 当前 Agent 声明的全部可用工具列表（不可变）。 */
    final List<ToolCallback> tools;
    /** 监听工具开始、完成、跳过等生命周期事件的外部监听器列表。 */
    final List<ToolCallLifecycleListener> toolCallListeners;
    /** 工具执行抛出异常时决定转换为文本还是向上抛出的处理器。 */
    final ToolExecutionExceptionProcessor toolExecutionExceptionProcessor;

    /** 一次用户提问允许的最大模型调用次数。 */
    final int maxModelIterations;

    /** 跨提问复用的会话存储，负责登记运行并提交消息和终态。 */
    final ConversationStore conversationStore;

    /** 标记本实例是否已受理聊天请求；受理后不重置，仅限制聊天入口复用，节点执行不检查。 */
    private boolean chatRequestAdmitted;

    /** 由 Builder 构造并严格校验工具来源、名称唯一性与必要依赖。 */
    private ReactAgent(Builder builder) {
        // 校验核心标识与模型客户端必填。
        Assert.hasText(builder.agentName, "Agent 名称不能为空");
        Assert.notNull(builder.chatModel, "必须提供 ChatModel");
        // 禁止在模型厂商扩展选项中偷渡服务端托管工具或额外 tools 字段。
        requireDeclaredProviderTools(builder.chatModel.getOptions());
        if (builder.chatModel.getOptions() instanceof ToolCallingChatOptions options) {
            // Spring AI 会在请求清单为空时回退到模型默认工具，声明必须只有一个来源。
            Assert.isTrue(options.getToolCallbacks() == null || options.getToolCallbacks().isEmpty(),
                    "工具必须通过 ReactAgent.Builder.tools 声明，不能配置在模型默认选项中");
        }
        // 校验会话持久化存储必填。
        Assert.notNull(builder.conversationStore, "必须提供对话存储");
        this.conversationStore = builder.conversationStore;
        this.agentName = builder.agentName;
        // 冻结工具清单，避免外部后续改动影响运行期权限范围。
        this.tools = List.copyOf(builder.tools);
        for (ToolCallback tool : tools) {
            String toolName = tool.getToolDefinition().name();
            // 每个工具必须有非空名称。
            Assert.hasText(toolName, "工具名称不能为空");
            // 当前运行时要求所有工具回执必须回流模型，不支持直接短路返回用户。
            Assert.isTrue(!tool.getToolMetadata().returnDirect(), "当前版本不支持 returnDirect 工具：" + toolName);
        }
        // 检测是否存在重名工具，避免工具路由歧义。
        List<String> duplicates = ToolUtils.getDuplicateToolNames(tools);
        Assert.isTrue(duplicates.isEmpty(), () -> "工具名称重复：" + String.join(", ", duplicates));
        // 冻结工具生命周期监听器与异常处理器。
        this.toolCallListeners = List.copyOf(builder.toolCallListeners);
        this.toolExecutionExceptionProcessor = builder.toolExecutionExceptionProcessor;
        this.chatModel = builder.chatModel;
        // 按 order 升序排列 before 钩子，并构造对应的逆序 after 钩子列表。
        this.hooks = builder.hooks.stream().sorted(Comparator.comparingInt(Hook::getOrder)).toList();
        this.afterHooks = new ArrayList<>(hooks);
        Collections.reverse(afterHooks);
        // 将统一注册的拦截器拆分为模型拦截器与工具拦截器两组，保留原有注册顺序。
        this.modelInterceptors = builder.interceptors.stream()
                .filter(ModelInterceptor.class::isInstance)
                .map(ModelInterceptor.class::cast)
                .toList();
        this.toolInterceptors = builder.interceptors.stream()
                .filter(ToolInterceptor.class::isInstance)
                .map(ToolInterceptor.class::cast)
                .toList();
        this.systemPrompt = builder.systemPrompt;
        this.nodeInstructionTemplate = builder.nodeInstructionTemplate;
        this.outputDataKey = builder.outputDataKey;
        this.maxModelIterations = builder.maxModelIterations;
        // 校验工具批次执行器必填。
        Assert.notNull(builder.toolBatchExecutor, "必须提供工具批次执行器");
        this.toolBatchExecutor = builder.toolBatchExecutor;
    }

    /** 受理一次已经登记好的聊天 Run，返回面向前端 SSE 的事件流并在后台线程驱动 ReAct 循环。 */
    public synchronized Flux<AgentEvent> streamAdmitted(AccountIdentity identity, String input, String sessionId,
            Map<String, Object> toolContext, QuestionReply questionReply, RunStartContext start,
            Consumer<Runnable> afterAdmission, Map<String, WorkflowStarter> workflows) {
        // 校验入参并保证单个 ReactAgent 实例只受理一次聊天请求。
        validateAdmission(input, sessionId);
        // 标记已受理，防止并发或重复调用同一实例。
        chatRequestAdmitted = true;
        // 记录服务端收到用户输入的精确时间，用于工具回执或恢复审计。
        Instant receivedAt = Instant.now();
        // 事件流是输出通道，Run 由受理后的任务驱动，不由浏览器的订阅生命周期驱动。
        Sinks.Many<AgentEvent> eventSink = Sinks.many().unicast().onBackpressureBuffer();
        // 把实际执行任务交给外部回调（如事务提交后）再投递到弹性线程池异步执行。
        afterAdmission.accept(() -> Schedulers.boundedElastic().schedule(() -> {
            try {
                // 每次受理创建独立的 ReAct 循环，轮次、会话和运行标识不跨 Run 共享。
                ReactLoop loop = new ReactLoop(this, identity, sessionId, start.getRunId(), toolContext,
                        eventSink::tryEmitNext, false, tools, new AtomicInteger(1),
                        new AtomicInteger(0));
                // 启动顶层聊天循环（含快照恢复、待答续跑、模型迭代与工作流交接）。
                loop.chat(input, questionReply, start, receivedAt, workflows);
            } finally {
                // 无论成功、失败还是交接工作流，最后都关闭事件流避免前端挂起。
                eventSink.tryEmitComplete();
            }
        }));
        // 立即返回只读事件流供调用方订阅推送。
        return eventSink.asFlux();
    }

    /** 校验聊天入口的基本参数以及单实例单次受理约束。 */
    private void validateAdmission(String input, String sessionId) {
        Assert.hasText(input, "用户输入不能为空");
        Assert.hasText(sessionId, "会话标识不能为空");
        Assert.state(!chatRequestAdmitted, "每个 ReactAgent 只能受理一次提问");
    }

    /** 返回 Agent 名称。 */
    public String agentName() { return agentName; }

    /** 返回工作流节点指令模板。 */
    public String nodeInstructionTemplate() { return nodeInstructionTemplate; }

    /** 返回工作流节点输出写入业务数据的键名。 */
    public String outputDataKey() { return outputDataKey; }

    /** 图内执行沿用当前 Run，只有模型完成回答后才更新节点输出。 */
    public Consumer<WorkflowNodeContext> asNode() {
        // 节点模式必须配置指令模板与输出键名。
        Assert.hasText(nodeInstructionTemplate, "工作流 Agent 必须配置 instruction");
        Assert.hasText(outputDataKey, "工作流 Agent 必须配置 outputKey");
        // 返回给工作流图注册的节点执行函数。
        return state -> state.runReact(this);
    }

    /** 为工作流节点构造子循环执行器，自动剥离 startWorkFlow 工具防止嵌套启动工作流。 */
    public WorkflowNodeContext.ReactNodeRunner nodeRunner(AccountIdentity identity, String sessionId, String runId,
            Map<String, Object> toolContext, Consumer<AgentEvent> eventConsumer,
            AtomicInteger nextMessageSequence, AtomicInteger runModelIteration) {
        // 工作流节点只拿到本次调用的工具子集；不修改顶层 Agent 的声明列表。
        List<ToolCallback> nodeTools = tools.stream()
                .filter(tool -> !com.dataagent.tool.workflow.StartWorkflowTool.NAME.equals(tool.getToolDefinition().name())).toList();
        // 返回可重复触发的节点执行回调，共享外层 Run 的消息序号和模型轮次计数器。
        return (frame, pending, answer, input) -> {
            ReactLoop loop = new ReactLoop(this, identity, sessionId, runId, toolContext, eventConsumer, true, nodeTools, nextMessageSequence, runModelIteration);
            return loop.run(frame, answer, input);
        };
    }

    /** 支持的供应商只能接收 Builder 声明的回调，不能另开服务端工具入口。 */
    static void requireDeclaredProviderTools(ChatOptions options) {
        // 提取供应商特定的 extraBody 扩展参数。
        Map<String, Object> extra = null;
        if (options instanceof OpenAiResponsesChatOptions responses) {
            // Responses API 禁止通过 hostedTools 绕过本地工具声明。
            Assert.isTrue(responses.getHostedTools() == null || responses.getHostedTools().isEmpty(),
                    "工具必须通过 ReactAgent.Builder.tools 声明，不支持 hostedTools");
            extra = responses.getExtraBody();
        } else if (options instanceof OpenAiChatOptions chat) {
            extra = chat.getExtraBody();
        }
        if (extra != null) {
            // 禁止在 extraBody 中私自注入工具或插件配置。
            for (String field : List.of("tools", "functions", "web_search_options", "plugins")) {
                Assert.isTrue(!extra.containsKey(field), "工具必须通过 ReactAgent.Builder.tools 声明，不能使用 extraBody." + field);
            }
        }
    }

    /** 顶层聊天将已受理 Run 交接给已注册工作流的启动入口。 */
    @FunctionalInterface
    public interface WorkflowStarter {
        /** 携带已确认需求、事件通道、当前序号/轮次、聊天快照以及待提交的工具回执启动工作流。 */
        void start(String confirmedRequest, Consumer<AgentEvent> eventConsumer, int nextSequence, int runModelIteration, CheckpointState admittedState,
                int assistantMessageSequence, List<org.springframework.ai.chat.messages.part.ToolResultPart> receipts);
    }

    /**
     * 配置单轮 Agent 使用的模型、存储和工具管理器。
     */
    @Setter
    @Accessors(fluent = true)
    public static final class Builder {

        /** 写入此构建器创建的 Agent 的工具上下文名称。 */
        private String agentName = DEFAULT_AGENT_NAME;

        /** 供新建 Agent 共用的模型客户端。 */
        private ChatModel chatModel;

        /** AgentHook 和 ModelHook 统一注册。 */
        private List<Hook> hooks = List.of();

        /** 模型与工具的环绕拦截器，首个注册者为最外层。 */
        private List<Interceptor> interceptors = List.of();

        /** 注入会话与执行状态的 ConversationStore；复用同一实例及 sessionId 可延续对话。 */
        private ConversationStore conversationStore;

        /** 应用于新建 Agent 的系统指令。 */
        private String systemPrompt = DEFAULT_SYSTEM_PROMPT;

        /** 工作流节点的用户消息模板，可通过 {key} 引用业务字段。 */
        private String nodeInstructionTemplate;

        /** 工作流节点完成后保存回答的业务字段。 */
        private String outputDataKey;

        /** 声明给当前 Agent 的可用工具列表。 */
        private List<ToolCallback> tools = List.of();
        /** 工具执行生命周期监听器列表。 */
        private List<ToolCallLifecycleListener> toolCallListeners = List.of();
        /** 默认将工具异常转换为错误文本回传模型，不直接中断整轮 Run。 */
        private ToolExecutionExceptionProcessor toolExecutionExceptionProcessor =
                DefaultToolExecutionExceptionProcessor.builder().alwaysThrow(false).build();

        /** 可跨 Agent 复用，不携带工具和监听器配置。 */
        private ToolBatchExecutor toolBatchExecutor = new ToolBatchExecutor();

        /** 新建 Agent 在单次提问中允许的模型调用次数。 */
        private int maxModelIterations = DEFAULT_MAX_MODEL_ITERATIONS;

        /** 创建默认配置的构建器。 */
        public Builder() {}

        /** 替换完整工具清单，节点不会继承此前配置的其他工具。 */
        public Builder tools(ToolCallback... tools) { return tools(List.of(tools)); }

        /** 以不可变副本替换当前工具清单。 */
        public Builder tools(List<? extends ToolCallback> tools) {
            this.tools = List.copyOf(tools);
            return this;
        }

        /** 配置可变参数形式的工具生命周期监听器。 */
        public Builder toolCallListeners(ToolCallLifecycleListener... listeners) {
            return toolCallListeners(List.of(listeners));
        }

        /** 以不可变副本替换工具生命周期监听器列表。 */
        public Builder toolCallListeners(List<? extends ToolCallLifecycleListener> listeners) {
            this.toolCallListeners = List.copyOf(listeners);
            return this;
        }

        /** 配置可变参数形式的 Hook 列表。 */
        public Builder hooks(Hook... hooks) { return hooks(List.of(hooks)); }

        /** 以不可变副本替换 Hook 列表。 */
        public Builder hooks(List<? extends Hook> hooks) {
            this.hooks = List.copyOf(hooks);
            return this;
        }

        /** 配置可变参数形式的拦截器列表。 */
        public Builder interceptors(Interceptor... interceptors) { return interceptors(List.of(interceptors)); }

        /** 以不可变副本替换拦截器列表。 */
        public Builder interceptors(List<? extends Interceptor> interceptors) {
            this.interceptors = List.copyOf(interceptors);
            return this;
        }

        /** 设置单次提问允许的最大模型调用轮次，必须为正数。 */
        public Builder maxModelIterations(int maxModelIterations) {
            Assert.isTrue(maxModelIterations > 0, "最大迭代次数必须大于 0");
            this.maxModelIterations = maxModelIterations;
            return this;
        }

        /** 完成校验并构建 ReactAgent 实例。 */
        public ReactAgent build() {
            return new ReactAgent(this);
        }
    }
}
