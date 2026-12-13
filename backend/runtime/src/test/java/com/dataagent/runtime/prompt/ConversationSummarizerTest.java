package com.dataagent.runtime.prompt;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.agent.AgentState;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import static org.junit.jupiter.api.Assertions.assertTrue;

class ConversationSummarizerTest {
    @Test
    void summarizationReplacesOlderMessages() {
        ChatModel summaryModel = new SummaryChatModel();
        ConversationSummarizer summarizer = new ConversationSummarizer(summaryModel, 20, 2);
        AgentState state = new AgentState(List.of(
                new SystemMessage("system"),
                new UserMessage("first question with enough content to exceed the small token threshold for summarization"),
                new AssistantMessage("first answer with enough content to ensure summary is shorter than original history"),
                new UserMessage("second question with additional details to keep token count high"),
                new AssistantMessage("second answer"),
                new UserMessage("latest question")
        ));
        AgentRunContext context = new AgentRunContext(new AccountIdentity(UUID.randomUUID()), "s", "r", "assistant",
                Map.of(), Map.of(), state, "latest question", null, false);
        summarizer.beforeModel(context, ToolCallingChatOptions.builder().build());

        List<Message> updated = state.messages();
        assertTrue(updated.stream().anyMatch(ConversationSummarySupport::isSummary));
        assertTrue(updated.size() < 6);
    }
}
