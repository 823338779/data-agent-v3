package com.dataagent.app.agent;

import com.dataagent.runtime.agent.ModelHook;
import com.dataagent.runtime.agent.OverAllState;
import com.dataagent.runtime.agent.RunnableConfig;
import com.dataagent.runtime.agent.hook.SummarizationHook;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import com.dataagent.runtime.agent.OverAllState.ReplaceAllWith;
import com.dataagent.runtime.helper.SummarizationHelper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.function.FunctionToolCallback;

import static org.assertj.core.api.Assertions.assertThat;

class SummarizationHookTest {

    @Test
    void countsToolArgumentsResultsAndDefinitionsTowardsTheInputWindow() {
        UserMessage question = new UserMessage("查找 <|endoftext|>");
        Prompt base = new Prompt(question);
        int baseline = SummarizationHelper.estimateTokens(base);
        String longText = "上下文占用 ".repeat(200);
        AssistantMessage request = AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("a", "function", "search", "{\"query\":\"" + longText + "\"}"))).build();
        FunctionToolCallback<Void, String> definition = FunctionToolCallback.builder("search", () -> "ok")
                .description(longText).build();
        ToolCallingChatOptions options = ToolCallingChatOptions.builder().toolCallbacks(definition).build();

        for (Prompt prompt : List.of(new Prompt(List.of(question, request)),
                new Prompt(List.of(question, receipt("a", longText))),
                new Prompt(List.of(question), options))) {
            assertThat(SummarizationHelper.estimateTokens(prompt)).isGreaterThan(baseline + 200);
        }
    }

    @Test
    void triggersAtTheThresholdAndIncludesToolArgumentsAndReceiptsInTheSummaryRequest() {
        SystemMessage system = new SystemMessage("系统指令");
        UserMessage question = new UserMessage("当前问题");
        AssistantMessage request = AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("call-1", "function", "search", "{\"q\":\"很长的参数\"}"))).build();
        ToolResponseMessage receipt = receipt("call-1", "数据库超时");
        FunctionToolCallback<Void, String> tool = FunctionToolCallback.builder("search", () -> "ok")
                .description("按关键字搜索").build();
        Prompt prompt = new Prompt(List.of(system, new UserMessage("旧问题"), request, receipt, question),
                ToolCallingChatOptions.builder().toolCallbacks(tool).build());
        int threshold = SummarizationHelper.estimateTokens(prompt);
        AtomicInteger calls = new AtomicInteger();
        ChatModel model = input -> {
            calls.incrementAndGet();
            assertThat(input.getUserMessage().getText()).contains("旧问题", "search", "很长的参数", "call-1", "数据库超时")
                    .doesNotContain("系统指令", "当前问题");
            return answer("{\"旧查询\":\"超时\"}");
        };

        assertThat(beforeModel(new SummarizationHook(model, threshold + 1, 1), prompt)).isEmpty();
        SummarizationHook hook = new SummarizationHook(model, threshold, 1);
        assertThat(beforeModel(hook, new Prompt(prompt.getInstructions()))).isEmpty();
        assertThat(calls.get()).isZero();
        List<Message> compressed = replacement(beforeModel(hook, prompt));
        assertThat(compressed).hasSize(3);
        assertThat(compressed.get(0)).isSameAs(system);
        assertThat(compressed.get(1)).isInstanceOf(SystemMessage.class);
        assertThat(compressed.get(1).getMetadata()).containsEntry("contextSummary", true);
        assertThat(compressed.get(1).getText()).contains("旧查询", "超时");
        assertThat(compressed.get(2)).isSameAs(question);
        assertThat(calls.get()).isOne();
        assertThat(prompt.getInstructions()).hasSize(5);
    }

    @Test
    void keepsTheCurrentQuestionAndWholeToolBatchWhenTheCutFallsBetweenReceipts() {
        UserMessage question = new UserMessage("当前问题");
        AssistantMessage calls = AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("a", "function", "search", "{}"),
                new AssistantMessage.ToolCall("b", "function", "search", "{}"))).build();
        ToolResponseMessage first = receipt("a", "结果 A");
        ToolResponseMessage second = receipt("b", "结果 B");
        Prompt prompt = new Prompt(List.of(new UserMessage("旧问题"), new AssistantMessage("旧回答".repeat(30)),
                question, calls, first, second));
        AtomicInteger summaries = new AtomicInteger();
        SummarizationHook hook = new SummarizationHook(input -> {
            summaries.incrementAndGet();
            return answer("{\"历史\":\"早期摘要\"}");
        }, 1, 1);

        List<Message> compressed = replacement(beforeModel(hook, prompt));
        assertThat(compressed.subList(1, compressed.size())).containsExactly(question, calls, first, second);
        assertThat(beforeModel(hook, new Prompt(compressed))).isEmpty();
        assertThat(summaries.get()).isOne();
    }

    @Test
    void keepsUnmentionedFactsAndUpdatesCorrectedFactsAcrossCompressions() {
        UserMessage question = new UserMessage("继续");
        ChatModel model = input -> answer(input.getUserMessage().getText().contains("最新修正")
                ? "```json\n{\"负责人\":\"李工\"}\n```"
                : "{\"验收代号\":\"墨竹-319\",\"备用分支\":\"release/old\",\"首次错误\":\"BAD_PATH\",\"负责人\":\"张工\"}");
        SummarizationHook hook = new SummarizationHook(model, 1, 1);
        List<Message> first = replacement(beforeModel(hook, new Prompt(List.of(
                new UserMessage("请在当前会话记住验收代号墨竹-319"), new AssistantMessage("工程回执".repeat(200)), question))));
        List<Message> second = replacement(beforeModel(hook, new Prompt(List.of(first.get(0), question,
                new AssistantMessage("最新修正：负责人改为李工。" + "工程回执".repeat(200)), new UserMessage("交接")))));

        assertThat(second).hasSize(2);
        assertThat(second.get(0).getText()).contains("墨竹-319", "release/old", "BAD_PATH", "李工").doesNotContain("张工");
    }

    @Test
    void keepsTheTextOfALegacyCheckpointWhenNewFactsAreAdded() {
        SystemMessage legacy = SystemMessage.builder().text("历史摘要\n旧版记录：第一次调用返回 OUT_OF_RANGE")
                .metadata(Map.of("contextSummary", true)).build();
        SummarizationHook hook = new SummarizationHook(input -> answer("{\"仓库\":\"sample\"}"), 1, 1);
        List<Message> messages = replacement(beforeModel(hook, new Prompt(List.of(legacy,
                new AssistantMessage("读取仓库".repeat(100)), new UserMessage("继续")))));

        assertThat(messages.get(0).getText()).contains("OUT_OF_RANGE", "sample");
    }

    @Test
    void skipsSummarizationWhenOnlyTheSystemAndCurrentQuestionCanBeKept() {
        Prompt prompt = new Prompt(List.of(new SystemMessage("系统指令"), new UserMessage("很长的问题".repeat(100))));
        SummarizationHook hook = new SummarizationHook(input -> { throw new AssertionError("没有可压缩的历史"); }, 1, 1);

        assertThat(beforeModel(hook, prompt)).isEmpty();
    }

    @Test
    void keepsOriginalMessagesWhenSummaryIsEmptyLongerOrUnavailable() {
        Prompt prompt = new Prompt(List.of(new UserMessage("旧问题"), new AssistantMessage("旧回答"),
                new UserMessage("当前问题")));
        for (ChatModel model : List.<ChatModel>of(input -> answer(" "), input -> answer("{\"事实\":\"" + "冗长的摘要".repeat(30) + "\"}"), input -> answer("无效格式"),
                input -> { throw new IllegalStateException(); })) {
            assertThat(beforeModel(new SummarizationHook(model, 1, 1), prompt)).isEmpty();
        }
    }

    private static Map<String, Object> beforeModel(ModelHook hook, Prompt prompt) {
        OverAllState state = new OverAllState(prompt.getInstructions());
        RunnableConfig config = new RunnableConfig("session", Map.of());
        if (prompt.getOptions() != null) config.context().put(ModelHook.MODEL_OPTIONS, prompt.getOptions());
        return hook.beforeModel(state, config).join();
    }

    private static List<Message> replacement(Map<String, Object> update) {
        return ((ReplaceAllWith) update.get(ModelHook.MESSAGES)).messages();
    }

    private static ToolResponseMessage receipt(String id, String text) {
        return ToolResponseMessage.builder().result(new ToolResultPart(id, "search", List.of(TextPart.of(text)),
                true, null, Map.of())).build();
    }

    private static ChatResponse answer(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }
}
