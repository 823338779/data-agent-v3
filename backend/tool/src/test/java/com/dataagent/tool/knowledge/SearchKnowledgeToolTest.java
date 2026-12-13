package com.dataagent.tool.knowledge;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.knowledge.KnowledgeBaseSummary;
import com.dataagent.model.knowledge.KnowledgeMatchSource;
import com.dataagent.model.knowledge.KnowledgeRetriever;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.model.knowledge.SearchKnowledgeArguments;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.exc.JsonNodeException;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;

class SearchKnowledgeToolTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @Test
    void catalogUpdatesOnlyTheOptionalKnowledgeBaseField() {
        SearchKnowledgeTool tool = new SearchKnowledgeTool((uid, query, kb, topK) -> List.of(), 5);
        String original = tool.getToolDefinition().inputSchema();
        String description = tool.getToolDefinition().description();
        assertTrue(description.contains("飞书"));
        assertTrue(description.contains("冲突"));
        assertTrue(description.contains("立即单独调用 ask_user"));
        assertTrue(description.contains("等待用户"));
        String path = "/properties/knowledgeBaseId";
        JsonNode base = JSON_MAPPER.readTree(original).at(path);
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        KnowledgeBaseSummary finance = new KnowledgeBaseSummary(first, "财务\n\"口径\"", "收入\\利润", 4, null);
        KnowledgeBaseSummary sales = new KnowledgeBaseSummary(second, "销售", "客户", 2, null);

        tool.setCatalog(List.of(finance, sales));
        JsonNode schema = JSON_MAPPER.readTree(tool.getToolDefinition().inputSchema());
        JsonNode field = schema.at(path);
        assertEquals(description, tool.getToolDefinition().description());
        assertEquals("uuid", field.get("format").asString());
        assertEquals(JSON_MAPPER.readTree("[\"query\"]"), schema.get("required"));
        assertEquals(JSON_MAPPER.valueToTree(List.of(first.toString(), second.toString())), field.get("enum"));
        String details = field.get("description").asString();
        assertTrue(details.startsWith(base.get("description").asString()));
        JsonNode entries = JSON_MAPPER.readTree(details.substring(details.lastIndexOf('\n') + 1));
        assertEquals(first.toString(), entries.at("/0/id").asString());
        assertEquals(finance.name(), entries.at("/0/name").asString());
        assertEquals(finance.description(), entries.at("/0/description").asString());
        assertEquals(4, entries.at("/0/documentCount").asInt());
        assertEquals(second.toString(), entries.at("/1/id").asString());

        tool.setCatalog(List.of(sales));
        String refreshed = tool.getToolDefinition().inputSchema();
        assertFalse(refreshed.contains(first.toString()));
        assertEquals(JSON_MAPPER.valueToTree(List.of(second.toString())), JSON_MAPPER.readTree(refreshed).at(path + "/enum"));
        tool.setCatalog(List.of());
        assertEquals(description, tool.getToolDefinition().description());
        assertEquals(original, tool.getToolDefinition().inputSchema());
    }

    @Test
    void missingAccountPrecedesMalformedInput() {
        SearchKnowledgeTool search = new SearchKnowledgeTool((uid, query, kb, topK) -> {
            throw new AssertionError("未登录时不能检索");
        }, 5);
        assertEquals("缺少当前账号上下文，无法检索知识库",
                search.execute(new SearchKnowledgeArguments("GMV", null, null), new ToolContext(Map.of())).error());
        assertEquals("{\"error\":\"缺少当前账号上下文，无法检索知识库\"}", search.call("{"));
    }

    @Test
    void validatesQueryAndKnowledgeBaseBeforeTopKOverflow() {
        SearchKnowledgeTool search = new SearchKnowledgeTool((uid, query, kb, topK) -> {
            throw new AssertionError("参数错误时不能检索");
        }, 5);
        ToolContext context = new ToolContext(Map.of(AccountToolContext.TOOL_CONTEXT_KEY,
                new AccountToolContext(UUID.randomUUID(), "repo", "tok", 1L, null)));
        assertThrows(JsonNodeException.class, () -> search.call("{\"query\":\"GMV\",\"topK\":2147483648}", context));
        assertEquals("参数 query 不能为空", JSON_MAPPER.readTree(
                search.call("{\"topK\":2147483648}", context)).path("error").asString());
        assertEquals("参数 knowledgeBaseId 不是合法的 UUID：bad", JSON_MAPPER.readTree(
                search.call("{\"query\":\"GMV\",\"knowledgeBaseId\":\"bad\",\"topK\":2147483648}", context))
                .path("error").asString());
    }

    @Test
    void emptyHitsAndFilesKeepTheirShapes() {
        SearchKnowledgeTool search = new SearchKnowledgeTool((uid, query, kb, topK) -> {
            assertEquals(5, topK);
            assertNull(kb);
            return List.of();
        }, 5);
        ToolContext context = new ToolContext(Map.of(AccountToolContext.TOOL_CONTEXT_KEY,
                new AccountToolContext(UUID.randomUUID(), "repo", "tok", 1L, null)));
        assertEquals(0, search.execute(new SearchKnowledgeArguments("GMV", null, null), context).hitCount());
        String query = "{\"query\":\" GMV \",\"knowledgeBaseId\":\"  \",\"topK\":\"7\"}";
        assertEquals(JSON_MAPPER.readTree("{\"query\":\"GMV\",\"hitCount\":0,\"hits\":[]}"),
                JSON_MAPPER.readTree(search.call(query, context)));
        assertTrue(JSON_MAPPER.readTree(search.call("{", context)).path("error").asString().startsWith("检索参数不是合法的 JSON"));
    }

    @Test
    void returnsJsonHitsAndClampsTopK() {
        UUID userId = UUID.randomUUID();
        UUID kbId = UUID.randomUUID();
        UUID docId = UUID.randomUUID();
        AtomicInteger capturedTopK = new AtomicInteger();
        AtomicReference<UUID> capturedKbId = new AtomicReference<>();

        KnowledgeRetriever retriever = (uid, query, kb, topK) -> {
            assertEquals(userId, uid);
            assertEquals("净利率口径", query);
            capturedKbId.set(kb);
            capturedTopK.set(topK);
            return List.of(new KnowledgeSearchHit(
                    docId + "#0", kbId, "财务口径", docId, "利润说明", "利润说明 > 净利率",
                    "扣非归母净利润 / 营业收入", 0.032,
                    List.of(KnowledgeMatchSource.BM25, KnowledgeMatchSource.VECTOR)));
        };

        SearchKnowledgeTool tool = new SearchKnowledgeTool(retriever, 5);
        ToolContext context = new ToolContext(Map.of(
                AccountToolContext.TOOL_CONTEXT_KEY,
                new AccountToolContext(userId, "repo", "tok", 1L, null)));

        String raw = tool.call("{\"query\":\"净利率口径\",\"knowledgeBaseId\":\"" + kbId + "\",\"topK\":99}", context);
        assertEquals(10, capturedTopK.get());
        assertEquals(kbId, capturedKbId.get());

        JsonNode root = JSON_MAPPER.readTree(raw);
        assertEquals("净利率口径", root.path("query").asString());
        assertEquals(1, root.path("hitCount").asInt());
        assertEquals("VECTOR", root.at("/hits/0/matchSources/1").asString());
        assertEquals(docId.toString(), root.at("/hits/0/documentId").asString());
        assertEquals("财务口径", root.path("hits").get(0).path("knowledgeBaseName").asString());
    }

    @Test
    void rejectsInvalidKnowledgeBaseUuidClearly() {
        UUID userId = UUID.randomUUID();
        SearchKnowledgeTool tool = new SearchKnowledgeTool((uid, query, kb, topK) -> List.of(), 5);
        ToolContext context = new ToolContext(Map.of(
                AccountToolContext.TOOL_CONTEXT_KEY,
                new AccountToolContext(userId, "repo", "tok", 1L, null)));

        String raw = tool.call("{\"query\":\"GMV\",\"knowledgeBaseId\":\"not-a-uuid\"}", context);
        assertTrue(raw.contains("knowledgeBaseId"));
    }

    @Test
    void returnsClearErrorMessageWhenRetrieverFails() {
        UUID userId = UUID.randomUUID();
        SearchKnowledgeTool tool = new SearchKnowledgeTool((uid, query, kb, topK) -> {
            throw new IllegalStateException("ES connection refused");
        }, 5);
        ToolContext context = new ToolContext(Map.of(
                AccountToolContext.TOOL_CONTEXT_KEY,
                new AccountToolContext(userId, "repo", "tok", 1L, null)));

        String raw = tool.call("{\"query\":\"GMV\"}", context);
        assertTrue(raw.contains("检索失败"));
        assertTrue(raw.contains("ES connection refused"));
    }
}
