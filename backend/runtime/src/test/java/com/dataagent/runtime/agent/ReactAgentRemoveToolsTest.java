package com.dataagent.runtime.agent;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ReactAgentRemoveToolsTest {

    @Test
    void removesSpecifiedToolsByNameAndPreservesOrder() {
        ToolCallback searchTool = new NamedStubToolCallback("search_knowledge");
        ToolCallback queryTool = new NamedStubToolCallback("query_sql");
        ToolCallback startWorkflowTool = new NamedStubToolCallback("startWorkFlow");
        ToolCallback commitTool = new NamedStubToolCallback("git_commit");

        ReactAgent agent = new ReactAgent.Builder()
                .agentName("spec-analyst")
                .chatModel(new NoOpChatModel())
                .conversationStore(new NoOpConversationStore())
                .tools(List.of(searchTool, queryTool, startWorkflowTool, commitTool))
                .removeTools("startWorkFlow", "git_commit")
                .build();

        List<String> names = agent.tools().stream().map(tool -> tool.getToolDefinition().name()).toList();
        assertEquals(List.of("search_knowledge", "query_sql"), names);
    }
}
