package com.datagent.agent;

import static org.assertj.core.api.Assertions.*;
import com.datagent.persistence.SessionMessage;
import java.util.*;
import org.junit.jupiter.api.Test;

class ConversationContextTest {
    private static final String PAID = "仅统计已支付订单";
    private static final String RECEIVED = "已完成订单查询";
    private static final String QUERY = "按地区拆开";

    @Test void summarizesOldTurnsWithoutMutatingOriginalHistory() {
        ArrayList<ConversationContext.Group> history = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            history.add(new ConversationContext.Group(i, 0, List.of(SessionMessage.user(i == 1 ? PAID : "x".repeat(180)),
                    SessionMessage.assistant("y".repeat(180), List.of()))));
        }
        ConversationContext context = new ConversationContext(null, history, 13, SessionMessage.user(QUERY), 1, 48);
        List<SessionMessage> view = context.prepare(1500, ConversationContextTest::size, (previous, source, inRun) -> {
            assertThat(source).isNotEmpty();
            return PAID;
        });
        assertThat(view).extracting(SessionMessage::content).anyMatch(text -> text.contains(PAID)).contains(QUERY);
        assertThat(context.checkpoint().throughTurn()).isPositive();
        assertThat(history.getFirst().messages().getFirst().content()).isEqualTo(PAID);
    }

    @Test void summarizesCompletedToolBatchWithoutDroppingUserRequest() {
        ConversationContext context = new ConversationContext(null, List.of(), 1, SessionMessage.user(QUERY), 1, 40);
        SessionMessage.ToolCall call = new SessionMessage.ToolCall("call", "query", "x".repeat(320));
        context.appendBatch(1, List.of(SessionMessage.assistant("", List.of(call)), SessionMessage.result(call, "y".repeat(1000), true)));
        List<SessionMessage> view = context.prepare(330, ConversationContextTest::size, (previous, source, inRun) -> {
            assertThat(source.getFirst().messages()).extracting(SessionMessage::toolCallId).contains("call");
            return RECEIVED;
        });
        assertThat(view).extracting(SessionMessage::content).contains(QUERY).anyMatch(text -> text.contains(RECEIVED));
        assertThat(view).noneMatch(message -> SessionMessage.TOOL.equals(message.role()));
        assertThat(context.checkpoint()).isNull();
    }

    @Test void retainsAllResultsOfLatestBatchWhenTheyFit() {
        ConversationContext context = new ConversationContext(null, List.of(), 1, SessionMessage.user(QUERY), 4, 40);
        SessionMessage.ToolCall old = new SessionMessage.ToolCall("old", "query", "{}");
        SessionMessage.ToolCall first = new SessionMessage.ToolCall("first", "query", "{}");
        SessionMessage.ToolCall second = new SessionMessage.ToolCall("second", "query", "{}");
        SessionMessage a = SessionMessage.result(first, "a".repeat(600) + PAID, true);
        SessionMessage b = SessionMessage.result(second, "b".repeat(600) + RECEIVED, true);
        context.appendBatch(1, List.of(SessionMessage.assistant("", List.of(old)), SessionMessage.result(old, "x".repeat(3000), true)));
        context.appendBatch(3, List.of(SessionMessage.assistant("", List.of(first, second)), a, b));
        // 预算只够保留最近一批，两条回执都应完整交付。
        List<SessionMessage> view = context.prepare(1450, ConversationContextTest::size, (prior, input, inRun) -> {
            throw new AssertionError("最近批次在预算内");
        });
        assertThat(view).containsSubsequence(a, b);
        assertThat(view.get(2).content()).startsWith("x".repeat(40)).endsWith("…（工具结果已截短）");
        assertThat(view.getFirst()).isEqualTo(SessionMessage.user(QUERY));
    }

    @Test void restoresLatestResultWhenSummarizingHistoryFreesEnoughSpace() {
        List<ConversationContext.Group> history = List.of(new ConversationContext.Group(1, 0, List.of(SessionMessage.user("x".repeat(1300)))));
        ConversationContext context = new ConversationContext(null, history, 2, SessionMessage.user(QUERY), 0, 40);
        SessionMessage.ToolCall call = new SessionMessage.ToolCall("latest", "query", "{}");
        SessionMessage result = SessionMessage.result(call, "y".repeat(600) + RECEIVED, true);
        context.appendBatch(1, List.of(SessionMessage.assistant("", List.of(call)), result));

        // 只有旧历史迫使本次请求压缩，成功摘要释放的空间应还给最近一批。
        List<SessionMessage> view = context.prepare(900, ConversationContextTest::size, (prior, input, inRun) -> PAID);
        assertThat(context.checkpoint().throughTurn()).isEqualTo(1);
        assertThat(view.getLast()).isEqualTo(result);
    }

    @Test void oversizedToolResultUsesBoundedPreviewAndKeepsProtocolPair() {
        ConversationContext context = new ConversationContext(null, List.of(), 1, SessionMessage.user(QUERY), 4, 40);
        SessionMessage.ToolCall call = new SessionMessage.ToolCall("big", "query", "{}");
        SessionMessage full = SessionMessage.result(call, "y".repeat(8000), true);
        context.appendBatch(1, List.of(SessionMessage.assistant("", List.of(call)), full));
        List<SessionMessage> view = context.prepare(400, ConversationContextTest::size, (prior, input, inRun) -> {
            throw new AssertionError("轻量裁剪足够，不应请求摘要");
        });
        assertThat(view.get(1).calls()).containsExactly(call);
        assertThat(view.getLast().toolCallId()).isEqualTo("big");
        assertThat(view.getLast().content()).startsWith("y".repeat(40)).endsWith("…（工具结果已截短）").hasSizeLessThan(100);
        assertThat(full.content()).hasSize(8000);
    }

    @Test void summaryFailurePreservesCheckpointAndStillChecksCapacity() {
        ConversationContext.Checkpoint checkpoint = new ConversationContext.Checkpoint(1, PAID);
        List<ConversationContext.Group> history = List.of(new ConversationContext.Group(2, 0, List.of(SessionMessage.user("x".repeat(200)))));
        ConversationContext context = new ConversationContext(checkpoint, history, 3, SessionMessage.user(QUERY), 0, 20);
        assertThatThrownBy(() -> context.prepare(100, ConversationContextTest::size, (prior, input, inRun) -> {
            throw new IllegalStateException("摘要不可用");
        })).hasMessageContaining("上下文");
        assertThat(context.checkpoint()).isEqualTo(checkpoint);
    }

    @Test void summarizesConsecutiveToolBatchesInExecutionOrder() {
        SessionMessage.ToolCall first = new SessionMessage.ToolCall("A", "query", "a".repeat(320));
        SessionMessage.ToolCall second = new SessionMessage.ToolCall("B", "query", "b".repeat(320));
        ConversationContext context = new ConversationContext(null, List.of(), 1, SessionMessage.user(QUERY), 1, 40);
        context.appendBatch(1, List.of(SessionMessage.assistant("", List.of(first)), SessionMessage.result(first, "甲", true)));
        context.appendBatch(3, List.of(SessionMessage.assistant("", List.of(second)), SessionMessage.result(second, "乙", true)));
        List<SessionMessage> view = context.prepare(220, ConversationContextTest::size, (previous, source, inRun) -> {
            // 第二次压缩接收第一批的摘要和后一批的原始回执。
            assertThat(previous).isEqualTo(source.getFirst().firstSeq() == 1 ? "" : "甲");
            return previous + source.getFirst().messages().getLast().content();
        });
        assertThat(view).extracting(SessionMessage::content).containsExactly(QUERY, "本轮已完成工作（仅作历史事实参考）：\n甲乙");
    }

    @Test void retainsEveryHistoricalUserMessageInItsOriginalPosition() {
        // 旧会话的一轮可能含多条用户消息，读取时原样保留它们和中间的助手回答。
        var prior = List.of(SessionMessage.user(PAID), SessionMessage.assistant(RECEIVED, List.of()), SessionMessage.user("  只看北京  "));
        var history = List.of(new ConversationContext.Group(1, 0, prior));
        ConversationContext context = new ConversationContext(null, history, 2, SessionMessage.user(QUERY), 1, 40);
        assertThat(context.prepare(600, ConversationContextTest::size, (a, b, c) -> RECEIVED))
                .containsExactly(prior.get(0), prior.get(1), prior.get(2), SessionMessage.user(QUERY));
    }

    @Test void keepsOriginalQuestionWhenItExceedsBudget() {
        SessionMessage user = SessionMessage.user("原文".repeat(200));
        ConversationContext context = new ConversationContext(null, List.of(), 1, user, 1, 40);
        assertThatThrownBy(() -> context.prepare(100, ConversationContextTest::size, (prior, source, inRun) -> {
            throw new AssertionError("不应摘要用户原文");
        })).hasMessageContaining("上下文");
        assertThat(context.prepare(600, ConversationContextTest::size, (a, b, c) -> "不调用"))
                .containsExactly(user);
    }

    private static int size(List<SessionMessage> messages) {
        return messages.stream().mapToInt(m -> m.content().length() + 10
                + m.calls().stream().mapToInt(c -> c.arguments().length()).sum()).sum();
    }
}
