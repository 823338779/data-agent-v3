package com.dataagent.runtime.prompt;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ContextCompressionStatus;
import com.dataagent.model.agent.ReactRunScope;
import com.dataagent.model.agent.RunContext;
import com.dataagent.runtime.agent.RecordingConversationStore;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.hookImpl.ConversationSummarizerHook;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConversationSummarizerTest {
    private final List<AgentEvent> events = new ArrayList<>();
    private final RunContext context = new RunContext(new AccountIdentity(UUID.randomUUID()), "s", "r", Map.of());
    private final RunExecution run = new RunExecution(context, events::add, new RecordingConversationStore());
    private final ToolCallingChatOptions options = ToolCallingChatOptions.builder().build();

    @Test
    void summarizationReplacesOlderMessages() {
        ChatModel summaryModel = new SummaryChatModel();
        ConversationSummarizerHook summarizer = new ConversationSummarizerHook(summaryModel, 20, 2);
        AgentLoopState state = new AgentLoopState(List.of(
                new SystemMessage("system"),
                new UserMessage("first question with enough content to exceed the small token threshold for summarization"),
                new AssistantMessage("first answer with enough content to ensure summary is shorter than original history"),
                new UserMessage("second question with additional details to keep token count high"),
                new AssistantMessage("second answer"),
                new UserMessage("latest question")
        ));
        summarizer.beforeModel(run, state, options, ReactRunScope.root());

        List<Message> updated = state.messages();
        assertTrue(updated.stream().anyMatch(ConversationSummarizerHook::isSummary));
        assertTrue(updated.size() < 6);
        summarizer.beforeModel(run, state, options, ReactRunScope.root());
        assertEquals(List.of(ContextCompressionStatus.RUNNING, ContextCompressionStatus.COMPLETED),
                events.stream().map(event -> event.getCompression().status()).toList());
    }

    @Test
    void emptySummaryReportsFailureAndKeepsTheOriginalContext() {
        List<Message> original = List.of(new UserMessage("原问题"), new AssistantMessage("原回答"), new UserMessage("新问题"));
        AgentLoopState state = new AgentLoopState(original);
        ChatModel empty = prompt -> new ChatResponse(List.of(new Generation(new AssistantMessage("  "))));
        new ConversationSummarizerHook(empty, 1, 1).beforeModel(run, state, options, ReactRunScope.root());

        assertEquals(original, state.messages());
        assertEquals(List.of(ContextCompressionStatus.RUNNING, ContextCompressionStatus.FAILED),
                events.stream().map(event -> event.getCompression().status()).toList());
    }
}
