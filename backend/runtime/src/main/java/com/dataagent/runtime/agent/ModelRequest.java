package com.dataagent.runtime.agent;

import java.util.ArrayList;
import java.util.List;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.runtime.helper.ConversationSummarySupport;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

/** 将系统规则与会话消息分开，让拦截器改写本次模型请求。 */
public class ModelRequest {
    private final SystemMessage systemMessage;
    private final List<Message> messages;
    private final ToolCallingChatOptions options;
    private final AgentRunContext runContext;

    public ModelRequest(SystemMessage systemMessage, List<Message> messages, ToolCallingChatOptions options,
                        AgentRunContext runContext) {
        this.systemMessage = systemMessage;
        this.messages = new ArrayList<>(messages);
        this.options = options;
        this.runContext = runContext;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static Builder builder(ModelRequest request) {
        return new Builder().systemMessage(request.systemMessage).messages(request.messages)
                .options(request.options).runContext(request.runContext);
    }

    /** 只提取第一条系统规则；摘要和其余消息仍属于会话历史。 */
    public static ModelRequest fromPrompt(Prompt prompt, AgentRunContext runContext) {
        SystemMessage system = null;
        List<Message> messages = new ArrayList<>();
        for (Message message : prompt.getInstructions()) {
            if (system == null && message instanceof SystemMessage candidate
                    && !ConversationSummarySupport.isSummary(message)) {
                system = candidate;
            } else {
                messages.add(message);
            }
        }
        return new ModelRequest(system, messages, toolOptions(prompt.getOptions()), runContext);
    }

    public Prompt toPrompt() {
        List<Message> instructions = new ArrayList<>();
        if (systemMessage != null) {
            instructions.add(systemMessage);
        }
        instructions.addAll(messages);
        return new Prompt(instructions, options);
    }

    static ToolCallingChatOptions toolOptions(ChatOptions options) {
        if (options == null) {
            return null;
        }
        if (options instanceof ToolCallingChatOptions toolOptions) {
            return toolOptions;
        }
        return ToolCallingChatOptions.builder().model(options.getModel())
                .frequencyPenalty(options.getFrequencyPenalty()).maxTokens(options.getMaxTokens())
                .presencePenalty(options.getPresencePenalty()).stopSequences(options.getStopSequences())
                .temperature(options.getTemperature()).topK(options.getTopK()).topP(options.getTopP()).build();
    }

    /** 没有独立系统规则时为空，摘要不会作为系统规则返回。 */
    public SystemMessage getSystemMessage() {
        return systemMessage;
    }

    public List<Message> getMessages() {
        return messages;
    }

    public ToolCallingChatOptions getOptions() {
        return options;
    }

    public AgentRunContext getRunContext() {
        return runContext;
    }

    public static class Builder {
        private SystemMessage systemMessage;
        private List<Message> messages = List.of();
        private ToolCallingChatOptions options;
        private AgentRunContext runContext;

        public Builder systemMessage(SystemMessage systemMessage) {
            this.systemMessage = systemMessage;
            return this;
        }

        public Builder messages(List<Message> messages) {
            this.messages = messages;
            return this;
        }

        public Builder options(ToolCallingChatOptions options) {
            this.options = options;
            return this;
        }

        public Builder runContext(AgentRunContext runContext) {
            this.runContext = runContext;
            return this;
        }

        public ModelRequest build() {
            return new ModelRequest(systemMessage, messages, options, runContext);
        }
    }
}
