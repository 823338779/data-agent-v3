package com.dataagent.runtime.agent;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ReactAgentDefaultToolsTest {

    @Test
    void preservesDefaultToolsAfterExplicitToolsAndDeduplicatesByName() {
        ToolCallback searchTool = new NamedStubToolCallback("search_knowledge");
        ToolCallback queryTool = new NamedStubToolCallback("query_sql");
        ToolCallback duplicateSearch = new NamedStubToolCallback("search_knowledge");

        ReactAgent agent = new ReactAgent.Builder()
                .agentName("spec-analyst")
                .chatModel(new NoOpChatModel())
                .conversationStore(new NoOpConversationStore())
                .defaultTools(List.of(searchTool))
                .tools(List.of(queryTool))
                .build();

        List<String> names = agent.tools().stream().map(tool -> tool.getToolDefinition().name()).toList();
        assertEquals(List.of("query_sql", "search_knowledge"), names);

        ReactAgent deduped = new ReactAgent.Builder()
                .agentName("main-chat")
                .chatModel(new NoOpChatModel())
                .conversationStore(new NoOpConversationStore())
                .defaultTools(List.of(searchTool))
                .tools(List.of(queryTool, duplicateSearch))
                .build();

        List<String> dedupedNames = deduped.tools().stream().map(tool -> tool.getToolDefinition().name()).toList();
        assertEquals(List.of("query_sql", "search_knowledge"), dedupedNames);
    }
}
