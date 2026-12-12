package com.dataagent.tool.knowledge;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.knowledge.KnowledgeMatchSource;
import com.dataagent.model.knowledge.KnowledgeRetriever;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SearchKnowledgeToolTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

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
