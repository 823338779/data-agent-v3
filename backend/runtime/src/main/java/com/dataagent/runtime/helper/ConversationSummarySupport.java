package com.dataagent.runtime.helper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 按摘要模型所见的历史文本估算 token，并标记可再次压缩的摘要消息。 */
public final class ConversationSummarySupport {
    private static final Encoding TOKENIZER = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.CL100K_BASE);
    private static final String SUMMARY_MARKER = "contextSummary";
    private static final String STRUCTURED_FACTS = "structuredFacts";
    private static final String SUMMARY_PREFIX = "历史摘要\n";
    private static final String LEGACY_SUMMARY = "历史摘要原文";

    private ConversationSummarySupport() {}

    public static SystemMessage summaryMessage(String summary) {
        return SystemMessage.builder().text(SUMMARY_PREFIX + summary)
                .metadata(Map.of(SUMMARY_MARKER, true)).build();
    }

    public static SystemMessage summaryMessage(ObjectNode facts) {
        return SystemMessage.builder().text(SUMMARY_PREFIX + facts)
                .metadata(Map.of(SUMMARY_MARKER, true, STRUCTURED_FACTS, true)).build();
    }

    public static void restoreSummaryFacts(Message summary, ObjectNode facts, JsonMapper jsonMapper) {
        if (Boolean.TRUE.equals(summary.getMetadata().get(STRUCTURED_FACTS))) {
            facts.setAll((ObjectNode) jsonMapper.readTree(summary.getText().substring(SUMMARY_PREFIX.length())));
        } else {
            facts.put(LEGACY_SUMMARY, summary.getText());
        }
    }

    public static void mergeSummaryFacts(ObjectNode facts, ObjectNode updates) {
        // 旧版自由文本独立保留；新事实按事项更新。
        updates.remove(LEGACY_SUMMARY);
        facts.setAll(updates);
    }

    public static boolean isSummary(Message message) {
        return Boolean.TRUE.equals(message.getMetadata().get(SUMMARY_MARKER));
    }

    /** 摘要只覆盖部分历史；在实际推理请求中说明证据边界，兼容已持久化的旧摘要。 */
    public static Prompt forInference(Prompt prompt) {
        List<Message> messages = prompt.getInstructions();
        for (int i = 0; i < messages.size(); i++) {
            if (isSummary(messages.get(i))) {
                List<Message> input = new ArrayList<>(messages);
                input.add(i + 1, new SystemMessage("本会话包括压缩之前的全部轮次，当前输入只覆盖部分历史。"
                        + "回顾工具使用时，以工具调用、回执和摘要中明确记载的事件为依据。以前助手对自身记忆的推断不是执行记录。"
                        + "遇到缺少执行依据的历史问题，该项只答“当前记录无法确认”，不要回答“没有”“从未”或推断历史不存在。"));
                return new Prompt(input, prompt.getOptions());
            }
        }
        return prompt;
    }

    /** 估算消息正文、工具参数、回执以及本轮声明的工具占用的输入 token 数。 */
    public static int estimateTokens(Prompt prompt) {
        int estimatedTokenCount = prompt.getInstructions().stream().mapToInt(ConversationSummarySupport::messageTokens).sum();
        if (prompt.getOptions() instanceof ToolCallingChatOptions options && options.getToolCallbacks() != null) {
            for (ToolCallback callback : options.getToolCallbacks()) {
                ToolDefinition tool = callback.getToolDefinition();
                estimatedTokenCount += TOKENIZER.countTokensOrdinary(tool.name() + "\n" + tool.description() + "\n" + tool.inputSchema());
            }
        }
        return estimatedTokenCount;
    }

    public static int messageTokens(Message message) {
        return TOKENIZER.countTokensOrdinary(historyText(message));
    }

    public static String historyText(Message message) {
        StringBuilder text = new StringBuilder(message.getMessageType().getValue()).append(": ");
        if (message.getText() != null) text.append(message.getText());
        if (message instanceof AssistantMessage assistant) {
            for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
                text.append("\n工具调用 ").append(call.id()).append(' ').append(call.name()).append(' ').append(call.arguments());
            }
        } else if (message instanceof ToolResponseMessage tool) {
            for (ToolResultPart result : tool.getResults()) {
                text.append(result.isError() ? "\n工具错误 " : "\n工具结果 ").append(result.id()).append(' ')
                        .append(result.name()).append(' ').append(result.toToolResponse().responseData());
            }
        }
        return text.toString();
    }
}
