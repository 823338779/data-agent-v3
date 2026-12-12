package com.dataagent.runtime.agent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.runtime.helper.ConversationSummarySupport;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

/** 将系统规则与会话消息分开，让拦截器改写本次模型请求。 */
@Data
@Builder(toBuilder = true)
@AllArgsConstructor
public final class ModelRequest {
    /** 本次请求的主系统提示词（不包含历史摘要系统消息）。 */
    private final SystemMessage systemMessage;
    /** 除主系统提示词外的全部会话历史消息（包含历史摘要、用户、助手和工具消息）。 */
    @Builder.Default
    private final List<Message> messages = List.of();
    /** 本次模型调用使用的工具与推理选项。 */
    private final ToolCallingChatOptions options;
    /** 当前运行的上下文信息（会话 ID、Run ID、轮次与工具上下文）。 */
    private final AgentRunContext runContext;
    /** 本次运行的状态业务数据只读视图（如 BeforeAgent 初始检索结果）。 */
    @Builder.Default
    private final Map<String, Object> businessData = Map.of();

    /** 提取第一条系统规则并携带当前状态业务数据视图。 */
    public static ModelRequest fromPrompt(Prompt prompt, AgentRunContext runContext, Map<String, Object> businessData) {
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
        return ModelRequest.builder()
                .systemMessage(system)
                .messages(List.copyOf(messages))
                .options((ToolCallingChatOptions) prompt.getOptions())
                .runContext(runContext)
                .businessData(businessData == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(businessData)))
                .build();
    }

    /** 将拆分开的系统提示词与会话历史重新拼回 Spring AI 的 Prompt 对象。 */
    public Prompt toPrompt() {
        List<Message> instructions = new ArrayList<>();
        if (systemMessage != null) {
            instructions.add(systemMessage);
        }
        instructions.addAll(messages);
        return new Prompt(instructions, options);
    }
}
