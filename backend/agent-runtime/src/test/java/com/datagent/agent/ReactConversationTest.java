package com.datagent.agent;

import com.alibaba.cloud.ai.graph.agent.hook.skills.ReadSkillTool;
import com.alibaba.cloud.ai.graph.agent.hook.skills.SkillsAgentHook;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelResponse;
import com.alibaba.cloud.ai.graph.skills.registry.classpath.ClasspathSkillRegistry;
import com.alibaba.cloud.ai.graph.streaming.ModelEvents;
import com.datagent.persistence.SessionMessage;
import com.datagent.tool.ToolInvocation;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.StreamingParts;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import static org.assertj.core.api.Assertions.assertThat;

class ReactConversationTest {
    private static final String SYSTEM = "你是 Data Agent。", QUESTION = "请回复";
    private static final String FIRST = "统计", SECOND = "完成", SNAPSHOT = "统计已完成";
    private static final String READ_ID = "read", UNKNOWN_ID = "unknown", UNREGISTERED = "unregistered";
    private static final String MISSING_ARGS = "{\"skill_name\":\"missing\"}", EMPTY_ARGS = "{}";
    private static final String MISSING_SKILL = "Skill not found", MISSING_TOOL = "Tool not available";
    private static final String DELTA = "增量 ", COMMITTED = "提交 ";

    @Test
    void deliversModelEventsBeforeTheFinalSnapshotAndKeepsItsCanonicalText() {
        CountDownLatch delivered = new CountDownLatch(2);
        RecordingTurn turn = new RecordingTurn() {
            @Override public void textDelta(String text) {
                super.textDelta(text);
                delivered.countDown();
            }
        };
        String answer = run(turn, prompt -> Flux.<ChatResponse>create(sink -> {
            for (String text : List.of(FIRST, SECOND)) {
                sink.next(response(AssistantMessage.builder()
                        .parts(List.of(StreamingParts.partial(TextPart.of(text), 0))).build()));
            }
            awaitDelivery(delivered);
            var snapshot = AssistantMessage.builder()
                    .parts(List.of(StreamingParts.complete(TextPart.of(SNAPSHOT), 0))).build();
            sink.next(ModelEvents.finalResponse(response(snapshot)));
            sink.complete();
        }).subscribeOn(Schedulers.boundedElastic(), false));
        assertThat(answer).isEqualTo(SNAPSHOT);
        assertThat(turn.events).containsExactly(DELTA + FIRST, DELTA + SECOND);
    }

    @Test
    void retriesAnEmptyReplyAndEndsAtTheFirstAnswer() {
        List<String> replies = new ArrayList<>(List.of("", SNAPSHOT));
        List<String> observed = new ArrayList<>();
        RecordingTurn turn = new RecordingTurn() {
            @Override public boolean afterModel(AssistantMessage reply) {
                observed.add(reply.getText());
                return reply.getText().isEmpty();
            }
        };
        String answer = run(turn, prompt -> {
            var options = (ToolCallingChatOptions) prompt.getOptions();
            assertThat(options.getToolCallbacks()).extracting(tool -> tool.getToolDefinition().name())
                    .contains(ReadSkillTool.READ_SKILL);
            return Flux.just(ModelEvents.finalResponse(response(new AssistantMessage(replies.removeFirst()))));
        });
        assertThat(answer).isEqualTo(SNAPSHOT);
        assertThat(observed).containsExactly("", SNAPSHOT);
    }

    @Test
    void recordsActualFrameworkResultsForMissingSkillsAndUnknownTools() {
        var batch = List.of(new AssistantMessage.ToolCall(READ_ID, "function", ReadSkillTool.READ_SKILL, MISSING_ARGS),
                new AssistantMessage.ToolCall(UNKNOWN_ID, "function", UNREGISTERED, EMPTY_ARGS));
        List<SessionMessage> receipts = new ArrayList<>();
        RecordingTurn turn = new RecordingTurn() {
            @Override public boolean afterModel(AssistantMessage reply) {
                if (reply.hasToolCalls()) {
                    assertThat(reply.getToolCalls()).containsExactlyElementsOf(batch);
                    events.add(FIRST);
                }
                return false;
            }
            @Override public void nativeToolStarted(SessionMessage.ToolCall call) { events.add(call.id()); }
            @Override public void nativeToolFinished(SessionMessage.ToolCall call, SessionMessage result) {
                receipts.add(result);
                events.add(COMMITTED + call.id());
            }
        };
        String answer = run(turn, prompt -> {
            if (receipts.isEmpty()) return Flux.just(ModelEvents.finalResponse(
                    response(AssistantMessage.builder().content(FIRST).toolCalls(batch).build())));
            var results = prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
                    .map(ToolResponseMessage.class::cast).flatMap(message -> message.getResults().stream()).toList();
            assertThat(results).extracting(ToolResultPart::id).containsExactly(READ_ID, UNKNOWN_ID);
            assertThat(results).allMatch(ToolResultPart::isError);
            return Flux.just(ModelEvents.finalResponse(response(new AssistantMessage(SNAPSHOT))));
        });
        assertThat(answer).isEqualTo(SNAPSHOT);
        assertThat(receipts).extracting(SessionMessage::toolCallId).containsExactly(READ_ID, UNKNOWN_ID);
        assertThat(receipts).extracting(SessionMessage::success).containsExactly(false, false);
        assertThat(receipts.getFirst().content()).contains(MISSING_SKILL);
        assertThat(receipts.getLast().content()).contains(MISSING_TOOL);
        assertThat(turn.events).containsExactly(FIRST, READ_ID, COMMITTED + READ_ID, COMMITTED + UNKNOWN_ID);
    }

    /** 框架为本测试复制技能支持文件的独立目录。 */
    @TempDir Path skillFiles;

    private String run(RecordingTurn turn, Function<Prompt, Flux<ChatResponse>> script) {
        ChatModel model = new ChatModel() {
            @Override public ChatOptions getOptions() { return ToolCallingChatOptions.builder().build(); }
            @Override public ChatResponse call(Prompt prompt) { throw new AssertionError("图应使用流式入口"); }
            @Override public Flux<ChatResponse> stream(Prompt prompt) { return script.apply(prompt); }
        };
        ClasspathSkillRegistry registry = ClasspathSkillRegistry.builder().basePath(skillFiles.toString()).build();
        try {
            SkillsAgentHook skills = SkillsAgentHook.builder().skillRegistry(registry).build();
            return new ReactConversation(skills, List.of())
                    .run(model, UUID.randomUUID().toString(), SYSTEM, QUESTION, turn);
        } finally {
            registry.close();
        }
    }

    private static ChatResponse response(AssistantMessage message) {
        return new ChatResponse(List.of(new Generation(message)));
    }

    private static class RecordingTurn extends ReactConversation.Turn {
        final List<String> events = new ArrayList<>();

        @Override public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
            return handler.call(request);
        }
        @Override public SessionMessage invokeTool(ToolDefinition definition, SessionMessage.ToolCall call, Function<ToolInvocation, String> nativeCall) {
            throw new AssertionError("此运行只注册了框架技能工具");
        }
        @Override public void textDelta(String text) { events.add(DELTA + text); }
        @Override public boolean afterModel(AssistantMessage reply) { return false; }
        @Override public void nativeToolStarted(SessionMessage.ToolCall call) { throw new AssertionError("不应调用工具"); }
        @Override public void nativeToolFinished(SessionMessage.ToolCall call, SessionMessage result) { throw new AssertionError("不应调用工具"); }
    }

    private static void awaitDelivery(CountDownLatch delivered) {
        try {
            assertThat(delivered.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
