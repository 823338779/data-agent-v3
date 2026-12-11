package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.runtime.hook.Hook;
import com.dataagent.runtime.interceptor.Interceptor;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.interceptor.ToolInterceptor;
import com.dataagent.runtime.persistence.ConversationStore;
import com.dataagent.runtime.toolexecutor.ToolBatchExecutor;
import com.dataagent.runtime.toolexecutor.ToolCallLifecycleListener;
import com.dataagent.runtime.workflow.WorkflowNodeContext;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import lombok.Getter;
import lombok.Setter;
import lombok.experimental.Accessors;
import org.springframework.ai.chat.messages.part.ToolResultPart;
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

/**
 * 不可变且可并发复用的 Agent 配置载体；每次提问或节点访问会创建独立的 {@link ReactLoop}。
 */
public final class ReactAgent {

    /** 构建器未指定限制时，单次提问允许的模型调用次数。 */
    private static final int DEFAULT_MAX_MODEL_ITERATIONS = 100;

    /** 工具上下文使用的默认 Agent 名称。 */
    private static final String DEFAULT_AGENT_NAME = "react_agent";

    /** 没有显式配置时随每次模型请求发送的系统指令。 */
    private static final String DEFAULT_SYSTEM_PROMPT = "你是一个能够使用工具完成任务的助手。根据工具结果回答，信息不足时说明限制。";

    /** 工作流节点和工具上下文使用的 Agent 名称。 */
    @Getter
    @Accessors(fluent = true)
    final String agentName;

    /** 负责本轮推理和流式输出的模型客户端。 */
    final ChatModel chatModel;

    /** 负责走拦截器链、流式聚合与校验的模型调用器。 */
    final ModelStreamCaller modelStreamCaller;

    /** before 正序执行，after 逆序执行；同优先级保持声明顺序。 */
    final List<Hook> hooks;
    /** 逆序排列的 Hook 列表，用于 afterModel 与 afterAgent 回调。 */
    final List<Hook> afterHooks;

    /** 环绕单个工具调用的拦截器链。 */
    final List<ToolInterceptor> toolInterceptors;

    /** 每次调用模型时放在历史记录之前的系统指令。 */
    final String systemPrompt;
    /** 作为工作流节点执行时的用户消息模板，支持 {key} 占位符替换。 */
    @Getter
    @Accessors(fluent = true)
    private final String nodeInstructionTemplate;
    /** 工作流节点完成后将模型最终回答写入业务数据的键名。 */
    @Getter
    @Accessors(fluent = true)
    private final String outputDataKey;

    /** 无状态的工具批次执行器。 */
    final ToolBatchExecutor toolBatchExecutor;

    /** 当前 Agent 声明的全部可用工具列表（不可变）。 */
    final List<ToolCallback> tools;
    /** 预建的“工具名 → 工具实现”查找表，供运行期快速校验与裁剪。 */
    final Map<String, ToolCallback> toolsByName;
    /** 监听工具开始、完成、跳过等生命周期事件的外部监听器列表。 */
    final List<ToolCallLifecycleListener> toolCallListeners;
    /** 工具执行抛出异常时决定转换为文本还是向上抛出的处理器。 */
    final ToolExecutionExceptionProcessor toolExecutionExceptionProcessor;

    /** 一次用户提问允许的最大模型调用次数。 */
    final int maxModelIterations;

    /** 跨提问复用的会话存储，负责登记运行并提交消息和终态。 */
    final ConversationStore conversationStore;

    /** 由 Builder 构造并严格校验工具来源、名称唯一性与必要依赖。 */
    private ReactAgent(Builder builder) {
        Assert.hasText(builder.agentName, "Agent 名称不能为空");
        Assert.notNull(builder.chatModel, "必须提供 ChatModel");
        requireDeclaredProviderTools(builder.chatModel.getOptions());
        if (builder.chatModel.getOptions() instanceof ToolCallingChatOptions options) {
            Assert.isTrue(options.getToolCallbacks() == null || options.getToolCallbacks().isEmpty(),
                    "工具必须通过 ReactAgent.Builder.tools 声明，不能配置在模型默认选项中");
        }
        Assert.notNull(builder.conversationStore, "必须提供对话存储");
        this.conversationStore = builder.conversationStore;
        this.agentName = builder.agentName;
        this.tools = List.copyOf(builder.tools);
        Map<String, ToolCallback> toolLookup = new LinkedHashMap<>();
        for (ToolCallback tool : tools) {
            String toolName = tool.getToolDefinition().name();
            Assert.hasText(toolName, "工具名称不能为空");
            Assert.isTrue(!tool.getToolMetadata().returnDirect(), "当前版本不支持 returnDirect 工具：" + toolName);
            toolLookup.put(toolName, tool);
        }
        List<String> duplicates = ToolUtils.getDuplicateToolNames(tools);
        Assert.isTrue(duplicates.isEmpty(), () -> "工具名称重复：" + String.join(", ", duplicates));
        this.toolsByName = Collections.unmodifiableMap(toolLookup);
        this.toolCallListeners = List.copyOf(builder.toolCallListeners);
        this.toolExecutionExceptionProcessor = builder.toolExecutionExceptionProcessor;
        this.chatModel = builder.chatModel;
        this.hooks = builder.hooks.stream().sorted(Comparator.comparingInt(Hook::getOrder)).toList();
        this.afterHooks = new ArrayList<>(hooks);
        Collections.reverse(afterHooks);
        List<ModelInterceptor> modelInterceptors = builder.interceptors.stream()
                .filter(ModelInterceptor.class::isInstance)
                .map(ModelInterceptor.class::cast)
                .toList();
        this.modelStreamCaller = new ModelStreamCaller(chatModel, modelInterceptors);
        this.toolInterceptors = builder.interceptors.stream()
                .filter(ToolInterceptor.class::isInstance)
                .map(ToolInterceptor.class::cast)
                .toList();
        this.systemPrompt = builder.systemPrompt;
        this.nodeInstructionTemplate = builder.nodeInstructionTemplate;
        this.outputDataKey = builder.outputDataKey;
        this.maxModelIterations = builder.maxModelIterations;
        Assert.notNull(builder.toolBatchExecutor, "必须提供工具批次执行器");
        this.toolBatchExecutor = builder.toolBatchExecutor;
    }

    /** 在当前线程同步驱动一次已受理的顶层聊天 Run，向 eventConsumer 持续推送事件。 */
    public void runChat(AccountIdentity identity, String input, String sessionId, Map<String, Object> toolContext,
            QuestionReply questionReply, RunStartContext start, Consumer<AgentEvent> eventConsumer,
            Map<String, WorkflowStarter> workflows) {
        Assert.hasText(input, "用户输入不能为空");
        Assert.hasText(sessionId, "会话标识不能为空");
        RunExecution execution = RunExecution.forChat(identity, sessionId, start.getRunId(), toolContext, eventConsumer);
        new ReactLoop(this, execution, tools, toolsByName).chat(input, questionReply, start, Instant.now(), workflows);
    }

    /** 图内执行沿用当前 Run，只有模型完成回答后才更新节点输出。 */
    public Consumer<WorkflowNodeContext> asNode() {
        Assert.hasText(nodeInstructionTemplate, "工作流 Agent 必须配置 instruction");
        Assert.hasText(outputDataKey, "工作流 Agent 必须配置 outputKey");
        return state -> state.runReact(this);
    }

    /** 为工作流节点构造子循环执行器，自动剥离 startWorkFlow 工具防止嵌套启动工作流。 */
    public WorkflowNodeContext.ReactNodeRunner nodeRunner(AccountIdentity identity, String sessionId, String runId,
            Map<String, Object> toolContext, Consumer<AgentEvent> eventConsumer,
            AtomicInteger nextMessageSequence, AtomicInteger runModelIteration) {
        List<ToolCallback> nodeTools = tools.stream()
                .filter(tool -> !com.dataagent.tool.workflow.StartWorkflowTool.NAME.equals(tool.getToolDefinition().name()))
                .toList();
        Map<String, ToolCallback> nodeToolsByName = new LinkedHashMap<>();
        nodeTools.forEach(tool -> nodeToolsByName.put(tool.getToolDefinition().name(), tool));
        RunExecution execution = RunExecution.forWorkflowNode(identity, sessionId, runId, toolContext, eventConsumer,
                nextMessageSequence, runModelIteration);
        return (frame, pending, answer, input) -> new ReactLoop(this, execution, nodeTools, nodeToolsByName).run(frame, answer, input);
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

    /** 顶层聊天将已受理 Run 交接给已注册工作流的启动入口。 */
    @FunctionalInterface
    public interface WorkflowStarter {
        /** 携带已确认需求、事件通道、当前序号/轮次、聊天快照以及待提交的工具回执启动工作流。 */
        void start(String confirmedRequest, Consumer<AgentEvent> eventConsumer, int nextSequence, int runModelIteration, CheckpointState admittedState,
                int assistantMessageSequence, List<ToolResultPart> receipts);
    }

    /** 配置 Agent 使用的模型、存储和工具。 */
    @Setter
    @Accessors(fluent = true)
    public static final class Builder {
        private String agentName = DEFAULT_AGENT_NAME;
        private ChatModel chatModel;
        private List<Hook> hooks = List.of();
        private List<Interceptor> interceptors = List.of();
        private ConversationStore conversationStore;
        private String systemPrompt = DEFAULT_SYSTEM_PROMPT;
        private String nodeInstructionTemplate;
        private String outputDataKey;
        private List<ToolCallback> tools = List.of();
        private List<ToolCallLifecycleListener> toolCallListeners = List.of();
        private ToolExecutionExceptionProcessor toolExecutionExceptionProcessor =
                DefaultToolExecutionExceptionProcessor.builder().alwaysThrow(false).build();
        private ToolBatchExecutor toolBatchExecutor = new ToolBatchExecutor();
        private int maxModelIterations = DEFAULT_MAX_MODEL_ITERATIONS;

        public Builder() {}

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

        public Builder maxModelIterations(int maxModelIterations) {
            Assert.isTrue(maxModelIterations > 0, "最大迭代次数必须大于 0");
            this.maxModelIterations = maxModelIterations;
            return this;
        }

        public ReactAgent build() {
            return new ReactAgent(this);
        }
    }
}
