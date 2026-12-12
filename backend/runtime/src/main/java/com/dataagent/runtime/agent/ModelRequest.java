package com.dataagent.runtime.agent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.runtime.helper.ConversationSummarySupport;
import lombok.Data;
import lombok.Setter;
import lombok.experimental.Accessors;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

/** 将系统规则与会话消息分开，让拦截器改写本次模型请求。 */
@Data
public class ModelRequest {
    /** 本次请求的主系统提示词（不包含历史摘要系统消息）。 */
    private final SystemMessage systemMessage;
    /** 除主系统提示词外的全部会话历史消息（包含历史摘要、用户、助手和工具消息）。 */
    private final List<Message> messages;
    /** 本次模型调用使用的工具与推理选项。 */
    private final ToolCallingChatOptions options;
    /** 当前运行的上下文信息（会话 ID、Run ID、轮次与工具上下文）。 */
    private final AgentRunContext runContext;
    /** 本次运行的状态业务数据只读视图（如 BeforeAgent 初始检索结果）。 */
    private final Map<String, Object> businessData;

    /** 构造一次模型请求对象，并复制消息列表防止外部共享修改。 */
    public ModelRequest(SystemMessage systemMessage, List<Message> messages, ToolCallingChatOptions options,
                        AgentRunContext runContext) {
        this(systemMessage, messages, options, runContext, Map.of());
    }

    /** 构造携带状态业务数据视图的模型请求对象。 */
    public ModelRequest(SystemMessage systemMessage, List<Message> messages, ToolCallingChatOptions options,
                        AgentRunContext runContext, Map<String, Object> businessData) {
        this.systemMessage = systemMessage;
        // 复制一份列表，确保不同拦截器之间的修改互不污染。
        this.messages = new ArrayList<>(messages);
        this.options = options;
        this.runContext = runContext;
        this.businessData = businessData == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(businessData));
    }

    /** 创建一个空的请求构建器。 */
    public static Builder builder() {
        return new Builder();
    }

    /** 基于已有请求创建构建器，方便拦截器只覆写其中个别字段。 */
    public static Builder builder(ModelRequest request) {
        return new Builder().systemMessage(request.systemMessage).messages(request.messages)
                .options(request.options).runContext(request.runContext).businessData(request.businessData);
    }

    /** 只提取第一条系统规则；摘要和其余消息仍属于会话历史。 */
    public static ModelRequest fromPrompt(Prompt prompt, AgentRunContext runContext) {
        return fromPrompt(prompt, runContext, Map.of());
    }

    /** 提取第一条系统规则并携带当前状态业务数据视图。 */
    public static ModelRequest fromPrompt(Prompt prompt, AgentRunContext runContext, Map<String, Object> businessData) {
        // 记录抽取出的第一条非摘要系统消息。
        SystemMessage system = null;
        // 收集其余属于会话历史的消息。
        List<Message> messages = new ArrayList<>();
        // 遍历原始 Prompt 中的所有指令消息。
        for (Message message : prompt.getInstructions()) {
            // 仅把第一条非历史摘要的 SystemMessage 视为主系统规则。
            if (system == null && message instanceof SystemMessage candidate
                    && !ConversationSummarySupport.isSummary(message)) {
                system = candidate;
            } else {
                // 其余消息（包括摘要系统消息、对话消息）按原顺序保留在历史列表中。
                messages.add(message);
            }
        }
        // 将普通 ChatOptions 规范化为 ToolCallingChatOptions 后组装 ModelRequest。
        return new ModelRequest(system, messages, toolOptions(prompt.getOptions()), runContext, businessData);
    }

    /** 将拆分开的系统提示词与会话历史重新拼回 Spring AI 的 Prompt 对象。 */
    public Prompt toPrompt() {
        List<Message> instructions = new ArrayList<>();
        // 若存在主系统规则，始终放在最前面。
        if (systemMessage != null) {
            instructions.add(systemMessage);
        }
        // 追加全部会话历史消息。
        instructions.addAll(messages);
        // 携带本次的工具与模型参数生成最终 Prompt。
        return new Prompt(instructions, options);
    }

    /** 将通用 ChatOptions 转换为可携带工具配置的 ToolCallingChatOptions。 */
    static ToolCallingChatOptions toolOptions(ChatOptions options) {
        // 未配置选项时返回 null，由调用方决定是否新建默认选项。
        if (options == null) {
            return null;
        }
        // 已经是 ToolCallingChatOptions 时直接复用，保留厂商专有扩展字段。
        if (options instanceof ToolCallingChatOptions toolOptions) {
            return toolOptions;
        }
        // 将基础采样与模型参数逐项复制到 ToolCallingChatOptions。
        return ToolCallingChatOptions.builder().model(options.getModel())
                .frequencyPenalty(options.getFrequencyPenalty()).maxTokens(options.getMaxTokens())
                .presencePenalty(options.getPresencePenalty()).stopSequences(options.getStopSequences())
                .temperature(options.getTemperature()).topK(options.getTopK()).topP(options.getTopP()).build();
    }

    /** ModelRequest 的流式构建器。 */
    @Setter
    @Accessors(fluent = true)
    public static class Builder {
        /** 待设置的系统提示词。 */
        private SystemMessage systemMessage;
        /** 待设置的会话消息列表，默认为空列表。 */
        private List<Message> messages = List.of();
        /** 待设置的工具与模型选项。 */
        private ToolCallingChatOptions options;
        /** 待设置的运行上下文。 */
        private AgentRunContext runContext;
        /** 待设置的状态业务数据只读视图。 */
        private Map<String, Object> businessData = Map.of();

        /** 构建不可变的 ModelRequest 实例。 */
        public ModelRequest build() {
            return new ModelRequest(systemMessage, messages, options, runContext, businessData);
        }
    }
}
