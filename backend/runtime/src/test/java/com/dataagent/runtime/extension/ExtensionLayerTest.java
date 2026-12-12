package com.dataagent.runtime.extension;

import com.dataagent.runtime.helper.ConversationTranscript;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.agent.AgentState;
import com.dataagent.runtime.agent.CapturingModelCallHandler;
import com.dataagent.runtime.agent.ModelRequest;
import com.dataagent.runtime.helper.ConversationSummarySupport;
import com.dataagent.runtime.hook.SummarizationHook;
import com.dataagent.runtime.interceptor.InterceptorChain;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.interceptor.SkillCatalogInterceptor;
import com.dataagent.runtime.interceptor.ToolInterceptor;
import com.dataagent.model.tool.ToolExecutionResult;
import com.dataagent.model.tool.ToolInvocation;
import com.dataagent.model.tool.ToolReceiptResult;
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
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;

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

        CheckpointState snapshot = ConversationTranscript.checkpoint(state);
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
        ChatModel summaryModel = new SummaryChatModel();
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

        ToolCallback readSkillTool = new ReadSkillToolCallback();
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolCallbacks(List.of(readSkillTool))
                .build();
        AgentRunContext context = new AgentRunContext("s1", "r1", "assistant", 1, 0, Map.of());
        ModelRequest request = ModelRequest.builder()
                .systemMessage(new SystemMessage("base"))
                .messages(List.of(new UserMessage("hi")))
                .options(options)
                .runContext(context)
                .build();

        ChatResponse expected = new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))));
        CapturingModelCallHandler handler = new CapturingModelCallHandler(expected);
        List<ChatResponse> responses = interceptor.interceptModel(request, handler).collectList().block();

        assertNotNull(handler.capturedRequest());
        assertTrue(handler.capturedRequest().getSystemMessage().getText().contains("demo-skill"));
        assertTrue(handler.capturedRequest().getSystemMessage().getText().contains("reference"));
        assertEquals(List.of(expected), responses);
    }

    @Test
    void interceptorChainExecutesOuterToInnerInRegistrationOrder() {
        List<String> modelOrder = new ArrayList<>();
        ModelInterceptor firstModelInterceptor = new RecordingModelInterceptor("first", modelOrder);
        ModelInterceptor secondModelInterceptor = new RecordingModelInterceptor("second", modelOrder);
        AgentRunContext context = new AgentRunContext("s1", "r1", "assistant", 1, 0, Map.of());
        ModelRequest modelRequest = ModelRequest.builder()
                .options(ToolCallingChatOptions.builder().build())
                .runContext(context)
                .build();
        InterceptorChain.chainModelInterceptors(List.of(firstModelInterceptor, secondModelInterceptor),
                new RecordingModelCallHandler("base", modelOrder)).call(modelRequest).collectList().block();

        assertEquals(List.of("first-before", "second-before", "base", "second-after", "first-after"), modelOrder);

        List<String> toolOrder = new ArrayList<>();
        ToolInterceptor firstToolInterceptor = new RecordingToolInterceptor("first", toolOrder);
        ToolInterceptor secondToolInterceptor = new RecordingToolInterceptor("second", toolOrder);
        ToolInvocation invocation = new ToolInvocation(
                new AssistantMessage.ToolCall("c1", "function", "echo", "{}"),
                context,
                new AgentState(List.of()));
        ToolExecutionResult executionResult = InterceptorChain.chainToolInterceptors(List.of(firstToolInterceptor, secondToolInterceptor), inv -> {
            toolOrder.add("base");
            return new ToolReceiptResult(new ToolResultPart("c1", "echo", List.of(TextPart.of("done")), false, null, Map.of()));
        }).call(invocation);

        ToolReceiptResult receiptResult = assertInstanceOf(ToolReceiptResult.class, executionResult);
        assertEquals("c1", receiptResult.receipt().id());
        assertEquals(List.of("first-before", "second-before", "base", "second-after", "first-after"), toolOrder);
    }
}
