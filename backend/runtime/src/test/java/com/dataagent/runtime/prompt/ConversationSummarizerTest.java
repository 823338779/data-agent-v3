package com.dataagent.runtime.prompt;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentLoopState;
import java.util.List;
import java.util.UUID;

import com.dataagent.runtime.hookImpl.ConversationSummarizerHook;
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
        ConversationSummarizerHook summarizer = new ConversationSummarizerHook(summaryModel, 20, 2);
        AgentLoopState state = new AgentLoopState(List.of(
                new SystemMessage("system"),
                new UserMessage("first question with enough content to exceed the small token threshold for summarization"),
                new AssistantMessage("first answer with enough content to ensure summary is shorter than original history"),
                new UserMessage("second question with additional details to keep token count high"),
                new AssistantMessage("second answer"),
                new UserMessage("latest question")
        ));
        summarizer.beforeModel(new AccountIdentity(UUID.randomUUID()), state, ToolCallingChatOptions.builder().build());

        List<Message> updated = state.messages();
        assertTrue(updated.stream().anyMatch(ConversationSummarizerHook::isSummary));
        assertTrue(updated.size() < 6);
    }
}
