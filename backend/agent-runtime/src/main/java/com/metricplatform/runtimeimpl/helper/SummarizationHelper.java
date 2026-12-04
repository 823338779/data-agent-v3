package com.metricplatform.runtimeimpl.helper;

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

/** 按摘要模型所见的历史文本估算 token，并标记可再次压缩的摘要消息。 */
public final class SummarizationHelper {
    private static final Encoding TOKENIZER = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.CL100K_BASE);
    private static final String SUMMARY_MARKER = "contextSummary";

    private SummarizationHelper() {}

    public static SystemMessage summaryMessage(String summary) {
        return SystemMessage.builder().text("历史摘要\n" + summary)
                .metadata(Map.of(SUMMARY_MARKER, true)).build();
    }

    public static boolean isSummary(Message message) {
        return Boolean.TRUE.equals(message.getMetadata().get(SUMMARY_MARKER));
    }

    /** 估算消息正文、工具参数、回执以及本轮声明的工具占用的输入 token 数。 */
    public static int estimateTokens(Prompt prompt) {
        int tokens = prompt.getInstructions().stream().mapToInt(SummarizationHelper::messageTokens).sum();
        if (prompt.getOptions() instanceof ToolCallingChatOptions options && options.getToolCallbacks() != null) {
            for (ToolCallback callback : options.getToolCallbacks()) {
                ToolDefinition tool = callback.getToolDefinition();
                tokens += TOKENIZER.countTokensOrdinary(tool.name() + "\n" + tool.description() + "\n" + tool.inputSchema());
            }
        }
        return tokens;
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
