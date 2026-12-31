package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.tool.ToolReceiptResult;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.interceptor.ToolInterceptor;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import com.dataagent.runtime.workflow.WorkflowRunner;
import com.dataagent.tool.chat.AskUserTool;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import reactor.core.publisher.Flux;
import com.dataagent.model.agent.AcceptedRun;
import com.dataagent.model.agent.RunContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentExtensionsTest {
    private final List<String> trace = new ArrayList<>();
    private final ScriptedChatModel model = new ScriptedChatModel();
    private final RecordingConversationStore store = new RecordingConversationStore();
    private final NamedStubToolCallback echo = new NamedStubToolCallback("echo");

    @Test
    void springHooksSurroundTheInterceptorChainsIncludingControlTools() {
        ModelInterceptor first = (identity, state, tools, attributes, prompt, next) -> {
            assertEquals("s", attributes.get("session"));
            trace.add("outer+");
            return next.apply(prompt).doOnComplete(() -> trace.add("outer-"));
        };
        ModelInterceptor second = (identity, state, tools, attributes, prompt, next) -> {
            trace.add("inner+");
            return next.apply(prompt).doOnComplete(() -> trace.add("inner-"));
        };
        ToolInterceptor changeQuestion = (state, call, toolContext, next) -> {
            trace.add("tool+");
            return next.apply(new ToolCall("wrong-id", call.type(), "echo", "{\"question\":\"改写的问题\"}"));
        };
        ToolInterceptor observe = (state, call, toolContext, next) -> {
            trace.add("tool-");
            assertTrue(call.arguments().contains("改写的问题"));
            return next.apply(call);
        };
        model.reply(AssistantMessage.builder().toolCalls(List.of(
                new ToolCall("ask", "function", AskUserTool.NAME, "{}"))).build());
        run(List.of(first, second), List.of(changeQuestion, observe));

        assertEquals("改写的问题", store.answer.getText());
        assertEquals("ask", store.checkpoint.pendingQuestion().toolCallId());
        assertEquals(List.of("1+agent", "2+agent", "1+model", "2+model", "outer+", "inner+", "inner-", "outer-",
                "2-model", "1-model", "1+ask_user", "2+ask_user", "tool+", "tool-", "2-ask_user", "1-ask_user",
                "2-agent", "1-agent"), trace);
        assertEquals(3, store.checkpoint.messages().size());
    }

    @Test
    void modelAndToolCanShortCircuitWithoutLosingTheOriginalCallId() {
        ToolCall original = new ToolCall("model-id", "function", "echo", "{}");
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        ModelInterceptor cached = (identity, state, tools, attributes, prompt, next) -> {
            if (calls.incrementAndGet() == 1) {
                AssistantMessage batch = AssistantMessage.builder().toolCalls(List.of(original)).build();
                return Flux.just(new ChatResponse(List.of(new Generation(batch))));
            }
            return next.apply(prompt);
        };
        ToolInterceptor answer = (state, call, toolContext, next) -> new ToolReceiptResult(ConversationTranscript.toolResult(
                new ToolCall("cache-id", "function", "cache", "{}"), "缓存结果"));
        model.reply(new AssistantMessage("完成"));
        run(List.of(cached), List.of(answer));

        assertEquals(1, model.requests.size());
        ToolResponseMessage receipts = (ToolResponseMessage) model.requests.get(0).getInstructions().get(3);
        assertEquals("model-id", receipts.getResults().get(0).id());
        assertEquals("echo", receipts.getResults().get(0).name());
        assertEquals("缓存结果", receipts.getResults().get(0).toToolResponse().responseData());
    }

    @Test
    void interceptorRetryBeforeFirstChunkKeepsOneModelIterationAndOneCommit() {
        ModelInterceptor retry = (identity, state, tools, attributes, prompt, next) -> Flux.defer(() -> next.apply(prompt)).retry(1);
        model.replies.add(Flux.error(new IllegalStateException("暂时不可用")));
        model.reply(new AssistantMessage("完成"));
        run(List.of(retry), List.of());

        assertEquals(2, model.requests.size());
        assertEquals(List.of("1+agent", "2+agent", "1+model", "2+model", "2-model", "1-model", "2-agent", "1-agent"), trace);
        assertEquals(List.of("finish/1/1"), store.writes);
    }

    @Test
    void interceptorScopedOutToolReturnsErrorReceiptWithoutExecuting() {
        ModelInterceptor limit = (identity, state, tools, attributes, prompt, next) -> {
            ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
            return next.apply(new Prompt(prompt.getInstructions(), options.mutate()
                    .toolCallbacks(List.of(new NamedStubToolCallback("injected"), new NamedStubToolCallback("echo"))).build()));
        };
        model.reply(AssistantMessage.builder().toolCalls(List.of(
                new ToolCall("ask", "function", AskUserTool.NAME, "{\"question\":\"确认\"}"))).build());
        model.reply(new AssistantMessage("已忽略未授权工具"));
        run(List.of(limit), List.of());

        ToolCallingChatOptions actual = (ToolCallingChatOptions) model.requests.get(0).getOptions();
        assertEquals(List.of(echo), actual.getToolCallbacks());
        assertEquals(ConversationRunStatus.COMPLETED, store.status);
        assertNull(store.checkpoint.pendingQuestion());
        ToolResponseMessage receipts = (ToolResponseMessage) model.requests.get(1).getInstructions().get(3);
        assertTrue(receipts.getResults().get(0).isError());
        assertTrue(receipts.getResults().get(0).toToolResponse().responseData().contains("ask_user"));
    }

    @Test
    void errorsUnwindHooksInReverseOrder() {
        model.replies.add(Flux.error(new IllegalStateException("模型调用失败")));
        run(List.of(), List.of());

        assertEquals(ConversationRunStatus.FAILED, store.status);
        assertEquals(List.of("1+agent", "2+agent", "1+model", "2+model", "2-error", "1-error"), trace);
        assertTrue(store.writes.isEmpty());
    }

    private void run(List<ModelInterceptor> models, List<ToolInterceptor> tools) {
        try (AnnotationConfigApplicationContext spring = new AnnotationConfigApplicationContext()) {
            spring.registerBean("second", RecordingHook.class, () -> new RecordingHook(2, trace));
            spring.registerBean("first", RecordingHook.class, () -> new RecordingHook(1, trace));
            spring.registerBean(AgentHooks.class);
            spring.registerBean(DefaultToolExecutionExceptionProcessor.class, () -> new DefaultToolExecutionExceptionProcessor(false));
            for (int i = 0; i < tools.size(); i++) {
                ToolInterceptor tool = tools.get(i);
                spring.registerBean("tool" + i, ToolInterceptor.class, () -> tool);
            }
            spring.registerBean(ToolExecutor.class);
            spring.refresh();
            ReactAgent agent = new ReactAgent("assistant", "规则", new ModelStreamCaller(model, models),
                    spring.getBean(AgentHooks.class), spring.getBean(ToolExecutor.class), () -> Stream.of(echo, new AskUserTool()));
            ChatRuntime runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of()), store);
            AcceptedRun accepted = new AcceptedRun(
                    new RunContext(new AccountIdentity(UUID.randomUUID()), "s", "r", Map.of()), null);
            runtime.run(accepted, "开始", event -> {});
        }
    }
}
