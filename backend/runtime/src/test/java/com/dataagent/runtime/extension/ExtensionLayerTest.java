package com.dataagent.runtime.extension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.runtime.agent.AgentState;
import com.dataagent.runtime.agent.ModelCallHandler;
import com.dataagent.runtime.agent.ModelRequest;
import com.dataagent.runtime.helper.ConversationSummarySupport;
import com.dataagent.runtime.hook.SummarizationHook;
import com.dataagent.runtime.interceptor.InterceptorChain;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.interceptor.SkillCatalogInterceptor;
import com.dataagent.runtime.interceptor.ToolCallHandler;
import com.dataagent.runtime.interceptor.ToolInterceptor;
import com.dataagent.runtime.toolexecutor.ToolInvocation;
import com.dataagent.tool.skills.FileSystemSkillRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Flux;

class ExtensionLayerTest {

    @Test
    void agentStateSupportsAppendReplaceBusinessDataAndDeepCopyCheckpoint() {
        AgentState state = new AgentState(List.of(new UserMessage("hello")));
        state.appendMessage(new AssistantMessage("hi"));
        assertEquals(2, state.messages().size());

        List<String> originalItems = new ArrayList<>(List.of("v1"));
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("items", originalItems);
        state.getBusinessData().put("draft", entry);

        CheckpointState snapshot = state.checkpoint();
        originalItems.add("v2");
        state.replaceMessages(List.of(new UserMessage("replaced")));

        assertEquals(1, state.messages().size());
        assertEquals(2, snapshot.executionState().messages().size());
        @SuppressWarnings("unchecked")
        Map<String, Object> copiedDraft = (Map<String, Object>) snapshot.businessData().get("draft");
        @SuppressWarnings("unchecked")
        List<String> copiedItems = (List<String>) copiedDraft.get("items");
        assertEquals(List.of("v1"), copiedItems);
    }

    @Test
    void summarizationHookReplacesOlderMessagesSynchronously() {
        ChatModel summaryModel = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                return new ChatResponse(List.of(new Generation(new AssistantMessage("{\"topic\":\"dbt\"}"))));
            }
        };
        SummarizationHook hook = new SummarizationHook(summaryModel, 20, 2);
        AgentState state = new AgentState(List.of(
                new SystemMessage("system"),
                new UserMessage("first question with enough content to exceed the small token threshold for summarization"),
                new AssistantMessage("first answer with enough content to ensure summary is shorter than original history"),
                new UserMessage("second question with additional details to keep token count high"),
                new AssistantMessage("second answer"),
                new UserMessage("latest question")
        ));
        AgentRunContext context = new AgentRunContext("s1", "r1", "assistant", 1, 0, Map.of());

        hook.beforeModel(state, ToolCallingChatOptions.builder().build(), context);

        List<Message> updated = state.messages();
        assertTrue(updated.stream().anyMatch(ConversationSummarySupport::isSummary));
        assertTrue(updated.size() < 6);
    }

    @Test
    void skillsInterceptorInjectsSkillCatalogAndReturnsFlux(@TempDir Path tempDir) throws IOException {
        Path skillDir = tempDir.resolve("demo-skill");
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve("SKILL.md"), """
                ---
                name: demo-skill
                description: Demo skill for testing
                ---
                Body instructions
                """);
        FileSystemSkillRegistry registry = new FileSystemSkillRegistry(tempDir);
        SkillCatalogInterceptor interceptor = new SkillCatalogInterceptor(registry);

        ToolCallback readSkillTool = new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return DefaultToolDefinition.builder()
                        .name("read_skill")
                        .description("read skill")
                        .inputSchema("{}")
                        .build();
            }

            @Override
            public String call(String toolInput) {
                return "";
            }
        };
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolCallbacks(List.of(readSkillTool))
                .build();
        AgentRunContext context = new AgentRunContext("s1", "r1", "assistant", 1, 0, Map.of());
        ModelRequest request = new ModelRequest(new SystemMessage("base"), List.of(new UserMessage("hi")), options, context);

        AtomicReference<ModelRequest> capturedRequest = new AtomicReference<>();
        ChatResponse expected = new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))));
        List<ChatResponse> responses = interceptor.interceptModel(request, nextRequest -> {
            capturedRequest.set(nextRequest);
            return Flux.just(expected);
        }).collectList().block();

        assertNotNull(capturedRequest.get());
        assertTrue(capturedRequest.get().getSystemMessage().getText().contains("demo-skill"));
        assertTrue(capturedRequest.get().getSystemMessage().getText().contains("reference"));
        assertEquals(List.of(expected), responses);
    }

    @Test
    void interceptorChainExecutesOuterToInnerInRegistrationOrder() {
        List<String> modelOrder = new ArrayList<>();
        ModelInterceptor firstModelInterceptor = new ModelInterceptor() {
            @Override
            public String getName() { return "first"; }

            @Override
            public Flux<ChatResponse> interceptModel(ModelRequest request, ModelCallHandler next) {
                modelOrder.add("first-before");
                Flux<ChatResponse> result = next.call(request);
                modelOrder.add("first-after");
                return result;
            }
        };
        ModelInterceptor secondModelInterceptor = new ModelInterceptor() {
            @Override
            public String getName() { return "second"; }

            @Override
            public Flux<ChatResponse> interceptModel(ModelRequest request, ModelCallHandler next) {
                modelOrder.add("second-before");
                Flux<ChatResponse> result = next.call(request);
                modelOrder.add("second-after");
                return result;
            }
        };
        AgentRunContext context = new AgentRunContext("s1", "r1", "assistant", 1, 0, Map.of());
        ModelRequest modelRequest = new ModelRequest(null, List.of(), ToolCallingChatOptions.builder().build(), context);
        InterceptorChain.chainModelInterceptors(List.of(firstModelInterceptor, secondModelInterceptor), req -> {
            modelOrder.add("base");
            return Flux.empty();
        }).call(modelRequest).collectList().block();

        assertEquals(List.of("first-before", "second-before", "base", "second-after", "first-after"), modelOrder);

        List<String> toolOrder = new ArrayList<>();
        ToolInterceptor firstToolInterceptor = new ToolInterceptor() {
            @Override
            public String getName() { return "first"; }

            @Override
            public ToolResultPart interceptToolCall(ToolInvocation invocation, ToolCallHandler next) {
                toolOrder.add("first-before");
                ToolResultPart result = next.call(invocation);
                toolOrder.add("first-after");
                return result;
            }
        };
        ToolInterceptor secondToolInterceptor = new ToolInterceptor() {
            @Override
            public String getName() { return "second"; }

            @Override
            public ToolResultPart interceptToolCall(ToolInvocation invocation, ToolCallHandler next) {
                toolOrder.add("second-before");
                ToolResultPart result = next.call(invocation);
                toolOrder.add("second-after");
                return result;
            }
        };
        ToolInvocation invocation = new ToolInvocation(
                new AssistantMessage.ToolCall("c1", "function", "echo", "{}"),
                context,
                new AgentState(List.of()));
        ToolResultPart toolReceipt = InterceptorChain.chainToolInterceptors(List.of(firstToolInterceptor, secondToolInterceptor), inv -> {
            toolOrder.add("base");
            return new ToolResultPart("c1", "echo", List.of(TextPart.of("done")), false, null, Map.of());
        }).call(invocation);

        assertEquals("c1", toolReceipt.id());
        assertEquals(List.of("first-before", "second-before", "base", "second-after", "first-after"), toolOrder);
    }
}
