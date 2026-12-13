package com.dataagent.runtime.prompt;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.knowledge.KnowledgeBaseSummary;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.runtime.agent.NamedStubToolCallback;
import com.dataagent.tool.knowledge.SearchKnowledgeTool;
import com.dataagent.tool.skills.FileSystemSkillRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class AgentPromptTest {
    private final UUID userId = UUID.randomUUID();
    private final List<Message> history = List.of(new SystemMessage("规则"), new UserMessage("问题"));

    private final SearchKnowledgeTool search = new SearchKnowledgeTool((id, query, kb, k) -> List.of(), 5);
    private final AccountIdentity identity = new AccountIdentity(userId);
    private final AgentState state = new AgentState(history);
    private final Map<String, AgentTool> tools = Map.of(SearchKnowledgeTool.NAME, search);
    private final Map<String, Object> attributes = new HashMap<>();

    @Test
    void onlyAdvertisesAvailableToolsAndLeavesHistoryUnchanged(@TempDir Path skills) throws IOException {
        Path directory = Files.createDirectory(skills.resolve("demo-skill"));
        Files.writeString(directory.resolve("SKILL.md"), """
                ---
                name: demo-skill
                description: Demo skill for testing
                ---
                这里是技能正文
                """);
        UUID baseId = UUID.randomUUID();
        KnowledgeContext knowledge = new KnowledgeContext((id, query, kb, k) -> List.of(), id -> {
            assertEquals(userId, id);
            return List.of(new KnowledgeBaseSummary(baseId, "财务口径", "收入指标说明", 2, Instant.now()));
        }, 5);
        SkillCatalogInterceptor catalog = new SkillCatalogInterceptor(new FileSystemSkillRegistry(skills));
        knowledge.beforeAgent(identity, "s", tools, "问题", null, attributes);
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolCallbacks(new NamedStubToolCallback("read_skill"), search).build();
        Prompt request = intercept(new Prompt(history, options), catalog, knowledge);
        String system = request.getInstructions().get(0).getText();
        assertTrue(system.startsWith("规则"));
        assertTrue(system.contains("demo-skill"));
        assertTrue(system.contains("reference"));
        assertFalse(system.contains("这里是技能正文"));
        assertFalse(system.contains("财务口径"));
        assertFalse(system.contains("可用知识库目录"));
        assertFalse(search.getToolDefinition().description().contains("财务口径"));
        JsonNode field = JsonMapper.builder().build().readTree(search.getToolDefinition().inputSchema())
                .at("/properties/knowledgeBaseId");
        assertEquals(baseId.toString(), field.at("/enum/0").asString());
        String description = field.get("description").asString();
        assertTrue(description.contains(baseId.toString()));
        assertTrue(description.contains("财务口径"));
        assertTrue(description.contains("收入指标说明"));
        assertTrue(description.contains("\"documentCount\":2"));
        assertEquals("规则", history.get(0).getText());
        assertEquals("问题", request.getUserMessage().getText());

        Prompt restricted = intercept(new Prompt(history, ToolCallingChatOptions.builder().build()), catalog, knowledge);
        assertEquals(history, restricted.getInstructions());
    }

    @Test
    void retrievalAndCatalogFailuresLeaveTheOriginalPromptUsable(@TempDir Path skills) throws IOException {
        KnowledgeContext knowledge = new KnowledgeContext((id, query, kb, k) -> {
            throw new IllegalStateException("检索超时");
        }, id -> {
            throw new IllegalStateException("目录不可用");
        }, 5);
        SkillCatalogInterceptor catalog = new SkillCatalogInterceptor(new FileSystemSkillRegistry(skills));
        String original = search.getToolDefinition().inputSchema();
        knowledge.beforeAgent(identity, "s", tools, "问题", null, attributes);
        assertTrue(attributes.isEmpty());
        assertEquals(original, search.getToolDefinition().inputSchema());
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolCallbacks(search).build();
        assertEquals(history, intercept(new Prompt(history, options), catalog, knowledge).getInstructions());
    }

    private Prompt intercept(Prompt prompt, SkillCatalogInterceptor catalog, KnowledgeContext knowledge) {
        AtomicReference<Prompt> captured = new AtomicReference<>();
        catalog.interceptModel(identity, state, tools, attributes, prompt, withSkills ->
                knowledge.interceptModel(identity, state, tools, attributes, withSkills, result -> {
                    captured.set(result);
                    return Flux.empty();
                })).blockLast();
        return captured.get();
    }
}
