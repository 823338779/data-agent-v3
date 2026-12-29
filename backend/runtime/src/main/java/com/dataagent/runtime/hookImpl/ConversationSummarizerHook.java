package com.dataagent.runtime.hookImpl;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ContextCompression;
import com.dataagent.model.agent.ContextCompressionStatus;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.hook.Hook;
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.core.annotation.Order;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

/** 在模型输入达到 token 阈值时，用一条摘要替换较早的工作消息。 */
@Slf4j
@Order(0)
public final class ConversationSummarizerHook implements Hook {
    /** 驱动摘要模型合并已有摘要与新增历史、输出简洁纯文本摘要的系统提示词。 */
    private static final SystemMessage SUMMARY_INSTRUCTION = new SystemMessage(
            "将已有摘要与新增历史合并为一份简洁的纯文本历史摘要，供后续对话继续使用。"
                    + "重点保留：用户目标与约束、已确认的关键事实（表名、字段、标识符、数值、错误码）、已完成的操作结论及未完成事项。"
                    + "以最新记录为准更新已有信息，删除冗余过程，不要编造未出现的内容。"
                    + "直接输出摘要正文，不要添加开场白或额外说明。");
    /** 使用 O200K_BASE 编码器估算消息与工具定义的输入 token 数。 */
    private static final Encoding TOKENIZER = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.O200K_BASE);
    /** 标识某条 SystemMessage 属于上下文历史摘要的元数据键。 */
    private static final String SUMMARY_MARKER = "contextSummary";
    /** 摘要消息正文固定前缀，二次压缩提取已有摘要正文时按此长度截取。 */
    private static final String SUMMARY_PREFIX = "历史摘要\n";

    /** 专门负责生成历史摘要的底层模型客户端。 */
    private final ChatModel summaryModel;
    /** 触发历史压缩的估算 token 阈值。 */
    private final int summaryTriggerTokenCount;
    /** 压缩时末尾原样保留的最近消息条数。 */
    private final int recentMessagesToKeep;

    /** 设置历史摘要压缩策略并校验阈值与保留条数均为正数。 */
    public ConversationSummarizerHook(ChatModel summaryModel, int summaryTriggerTokenCount, int recentMessagesToKeep) {
        Assert.isTrue(summaryTriggerTokenCount > 0, "摘要触发阈值必须大于 0");
        Assert.isTrue(recentMessagesToKeep > 0, "至少保留一条最近消息");
        this.summaryModel = summaryModel;
        this.summaryTriggerTokenCount = summaryTriggerTokenCount;
        this.recentMessagesToKeep = recentMessagesToKeep;
    }

    @Override
    public void beforeModel(RunExecution run, AgentLoopState state, ToolCallingChatOptions options) {
        Prompt prompt = new Prompt(state.messages(), options);
        List<Message> messages = prompt.getInstructions();
        if (messages.size() <= recentMessagesToKeep) return;
        int tokensBefore = estimateTokens(prompt);
        if (tokensBefore < summaryTriggerTokenCount) return;

        int summaryRangeEndIndex = messages.size() - recentMessagesToKeep;
        // 回执可能按调用拆成多条。保留其中任意一条时，向前保留整批调用和回执。
        while (summaryRangeEndIndex > 0 && messages.get(summaryRangeEndIndex) instanceof ToolResponseMessage) {
            summaryRangeEndIndex--;
        }

        UserMessage question = prompt.getUserMessage();
        List<Message> messagesToSummarize = new ArrayList<>();
        List<Message> retainedMessages = new ArrayList<>();
        int summaryIndex = 0;
        // 将分界点之前的消息拆分为“原样保留”和“待压缩”两部分；压缩后新摘要会插回第一条待压缩消息的位置，
        // 最终顺序为：【前置保留消息（如开头系统提示词），新摘要，后置保留消息（如本轮用户提问），末尾原样保留区间】。
        for (Message message : messages.subList(0, summaryRangeEndIndex)) {
            // 本轮用户提问和普通系统提示词不参与压缩，原样保留。
            if (message == question || (message instanceof SystemMessage && !isSummary(message))) {
                retainedMessages.add(message);
            } else {
                if (messagesToSummarize.isEmpty()) {
                    // 记录第一条待压缩消息对应的插入下标，使新摘要留在原时间线位置，而不会排到后置保留消息之后。
                    summaryIndex = retainedMessages.size();
                }
                messagesToSummarize.add(message);
            }
        }

        // 若没有新增的待压缩历史（为空，或仅剩一条已有的旧摘要），无需重复调用摘要模型。
        if (messagesToSummarize.isEmpty() || (messagesToSummarize.size() == 1 && isSummary(messagesToSummarize.get(0)))) {
            return;
        }

        String visitId = run.workflow().inWorkflow() ? run.workflow().runningSnapshot().nodeVisitId() : null;
        int count = messagesToSummarize.size();
        run.reportCompression(new ContextCompression(ContextCompressionStatus.RUNNING, visitId, count, tokensBefore, null, null));
        long started = System.nanoTime();
        SystemMessage summaryMessage = callModelForSummarize(messagesToSummarize);
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        if (summaryMessage == null) {
            run.reportCompression(new ContextCompression(ContextCompressionStatus.FAILED, visitId, count, tokensBefore, null, durationMs));
            return;
        }

        // 将新摘要插回待压缩区间的起始位置，并在末尾原样追加最近消息区间。
        retainedMessages.add(summaryIndex, summaryMessage);
        retainedMessages.addAll(messages.subList(summaryRangeEndIndex, messages.size()));
        state.replaceMessages(retainedMessages);
        int tokensAfter = estimateTokens(new Prompt(retainedMessages, options));
        run.reportCompression(new ContextCompression(ContextCompressionStatus.COMPLETED, visitId, count, tokensBefore, tokensAfter, durationMs));
    }

    /** 判断给定消息是否是由运行时生成的历史摘要系统消息。 */
    public static boolean isSummary(Message message) {
        return Boolean.TRUE.equals(message.getMetadata().get(SUMMARY_MARKER));
    }

    /** 调用摘要模型合并已有摘要与新增历史，返回新的纯文本摘要系统消息；失败或无有效输出时返回 null。 */
    private SystemMessage callModelForSummarize(List<Message> messagesToSummarize) {
        String existingSummary = "";
        StringBuilder newHistory = new StringBuilder();
        for (Message message : messagesToSummarize) {
            if (isSummary(message)) {
                existingSummary = message.getText().substring(SUMMARY_PREFIX.length());
            } else {
                if (!newHistory.isEmpty()) {
                    newHistory.append('\n');
                }
                newHistory.append(historyText(message));
            }
        }
        String inputText = existingSummary.isEmpty()
                ? "新增历史\n" + newHistory
                : "已有摘要\n" + existingSummary + "\n\n新增历史\n" + newHistory;
        try {
            Generation result = summaryModel.call(new Prompt(List.of(SUMMARY_INSTRUCTION, new UserMessage(inputText)))).getResult();
            if (result == null || result.getOutput().hasToolCalls()) return null;
            FinishReasonCategory finishReason = result.getMetadata().getFinishReasonCategory();
            if (finishReason == FinishReasonCategory.TRUNCATED || finishReason == FinishReasonCategory.FILTERED) return null;
            String summaryText = result.getOutput().getText();
            if (!StringUtils.hasText(summaryText)) return null;
            return SystemMessage.builder().text(SUMMARY_PREFIX + summaryText.trim())
                    .metadata(Map.of(SUMMARY_MARKER, true)).build();
        } catch (RuntimeException failure) {
            log.warn("生成历史摘要失败，沿用原始消息：{}", failure.getClass().getSimpleName());
            return null;
        }
    }

    /** 估算消息正文、工具参数、回执以及本轮声明的工具占用的输入 token 数。 */
    private static int estimateTokens(Prompt prompt) {
        // 先累加所有消息的 token 估算值。
        int estimatedTokenCount = prompt.getInstructions().stream().mapToInt(ConversationSummarizerHook::messageTokens).sum();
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
    private static int messageTokens(Message message) {
        return TOKENIZER.countTokensOrdinary(historyText(message));
    }

    /** 将任意类型的对话消息渲染为供摘要模型阅读和 token 估算的纯文本。 */
    private static String historyText(Message message) {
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
