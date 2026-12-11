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
    /** 使用 CL100K_BASE 编码器估算消息与工具定义的输入 token 数。 */
    private static final Encoding TOKENIZER = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.CL100K_BASE);
    /** 标识某条 SystemMessage 属于上下文历史摘要的元数据键。 */
    private static final String SUMMARY_MARKER = "contextSummary";
    /** 标识该摘要消息内部采用结构化 JSON 事实表的元数据键。 */
    private static final String STRUCTURED_FACTS = "structuredFacts";
    /** 摘要消息正文固定前缀，反序列化结构化事实时按此长度截取。 */
    private static final String SUMMARY_PREFIX = "历史摘要\n";
    /** 兼容旧版自由文本摘要时在事实表中保留的固定键名。 */
    private static final String LEGACY_SUMMARY = "历史摘要原文";

    /** 工具类不允许实例化。 */
    private ConversationSummarySupport() {}

    /** 构造一条自由文本形式的历史摘要系统消息。 */
    public static SystemMessage summaryMessage(String summary) {
        return SystemMessage.builder().text(SUMMARY_PREFIX + summary)
                .metadata(Map.of(SUMMARY_MARKER, true)).build();
    }

    /** 构造一条结构化 JSON 事实表形式的历史摘要系统消息。 */
    public static SystemMessage summaryMessage(ObjectNode facts) {
        return SystemMessage.builder().text(SUMMARY_PREFIX + facts)
                .metadata(Map.of(SUMMARY_MARKER, true, STRUCTURED_FACTS, true)).build();
    }

    /** 将已有摘要消息中的事实还原到目标 ObjectNode，兼容旧版纯文本摘要。 */
    public static void restoreSummaryFacts(Message summary, ObjectNode facts, JsonMapper jsonMapper) {
        // 新版结构化摘要：去掉固定前缀后解析 JSON 并合并所有键值。
        if (Boolean.TRUE.equals(summary.getMetadata().get(STRUCTURED_FACTS))) {
            facts.setAll((ObjectNode) jsonMapper.readTree(summary.getText().substring(SUMMARY_PREFIX.length())));
        } else {
            // 旧版自由文本摘要：完整保留在 LEGACY_SUMMARY 键下不丢失。
            facts.put(LEGACY_SUMMARY, summary.getText());
        }
    }

    /** 将本轮新提取的事实增量合并进总事实表。 */
    public static void mergeSummaryFacts(ObjectNode facts, ObjectNode updates) {
        // 旧版自由文本独立保留；新事实按事项更新。
        updates.remove(LEGACY_SUMMARY);
        facts.setAll(updates);
    }

    /** 判断给定消息是否是由运行时生成的历史摘要系统消息。 */
    public static boolean isSummary(Message message) {
        return Boolean.TRUE.equals(message.getMetadata().get(SUMMARY_MARKER));
    }

    /** 摘要只覆盖部分历史；在实际推理请求中说明证据边界，兼容已持久化的旧摘要。 */
    public static Prompt forInference(Prompt prompt) {
        List<Message> messages = prompt.getInstructions();
        for (int i = 0; i < messages.size(); i++) {
            if (isSummary(messages.get(i))) {
                // 在历史摘要消息正后方临时插入证据边界说明，不修改持久化工作状态。
                List<Message> input = new ArrayList<>(messages);
                input.add(i + 1, new SystemMessage("本会话包括压缩之前的全部轮次，当前输入只覆盖部分历史。"
                        + "回顾工具使用时，以工具调用、回执和摘要中明确记载的事件为依据。以前助手对自身记忆的推断不是执行记录。"
                        + "遇到缺少执行依据的历史问题，该项只答“当前记录无法确认”，不要回答“没有”“从未”或推断历史不存在。"));
                return new Prompt(input, prompt.getOptions());
            }
        }
        // 未发生过历史压缩时原样返回 Prompt。
        return prompt;
    }

    /** 估算消息正文、工具参数、回执以及本轮声明的工具占用的输入 token 数。 */
    public static int estimateTokens(Prompt prompt) {
        // 先累加所有消息的 token 估算值。
        int estimatedTokenCount = prompt.getInstructions().stream().mapToInt(ConversationSummarySupport::messageTokens).sum();
        // 再加上当前声明给模型的工具名称、描述和 JSON Schema 占用的 token。
        if (prompt.getOptions() instanceof ToolCallingChatOptions options && options.getToolCallbacks() != null) {
            for (ToolCallback callback : options.getToolCallbacks()) {
                ToolDefinition tool = callback.getToolDefinition();
                estimatedTokenCount += TOKENIZER.countTokensOrdinary(tool.name() + "\n" + tool.description() + "\n" + tool.inputSchema());
            }
        }
        return estimatedTokenCount;
    }

    /** 估算单条消息按摘要输入文本格式化后的 token 数。 */
    public static int messageTokens(Message message) {
        return TOKENIZER.countTokensOrdinary(historyText(message));
    }

    /** 将任意类型的对话消息渲染为供摘要模型阅读和 token 估算的纯文本。 */
    public static String historyText(Message message) {
        // 以消息角色作为前缀。
        StringBuilder text = new StringBuilder(message.getMessageType().getValue()).append(": ");
        // 追加可见正文（若有）。
        if (message.getText() != null) text.append(message.getText());
        if (message instanceof AssistantMessage assistant) {
            // 助手消息中的工具调用参数同样计入历史文本与 token 估算。
            for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
                text.append("\n工具调用 ").append(call.id()).append(' ').append(call.name()).append(' ').append(call.arguments());
            }
        } else if (message instanceof ToolResponseMessage tool) {
            // 工具响应消息按正常结果或错误分别展开每条回执。
            for (ToolResultPart result : tool.getResults()) {
                text.append(result.isError() ? "\n工具错误 " : "\n工具结果 ").append(result.id()).append(' ')
                        .append(result.name()).append(' ').append(result.toToolResponse().responseData());
            }
        }
        return text.toString();
    }
}
