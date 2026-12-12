package com.dataagent.tool.knowledge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.knowledge.KnowledgeBaseSummary;
import com.dataagent.model.knowledge.KnowledgeMatchSource;
import com.dataagent.model.knowledge.KnowledgeRetriever;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import lombok.Getter;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.util.StringUtils;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

/** 供所有 ReAct Agent 自主调用的混合知识检索工具（BM25 + 向量 + RRF）。 */
public final class SearchKnowledgeTool implements ToolCallback {

    public static final String NAME = "search_knowledge";
    private static final int MIN_TOP_K = 1;
    private static final int MAX_TOP_K = 10;
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final String INPUT_SCHEMA = """
            {"type":"object","properties":{
              "query":{"type":"string","description":"用于混合检索的关键词、指标名、业务术语或自然语言问题"},
              "knowledgeBaseId":{"type":"string","description":"可选，限定检索的知识库 UUID；不传则检索当前账号全部知识库"},
              "topK":{"type":"integer","minimum":1,"maximum":10,"description":"可选，返回最相关的片段数量，范围 1 到 10"}
            },"required":["query"],"additionalProperties":false}
            """;

    private static final String DESCRIPTION = "检索用户知识库中的 Markdown 文档（结合关键词 BM25 与向量语义混合召回）。"
            + "需要查询业务口径、术语定义、字段说明或历史规范时调用。";
    private static final ToolDefinition DEFAULT_DEFINITION = definition(DESCRIPTION);

    private final KnowledgeRetriever retriever;
    private final int defaultTopK;
    @Getter
    private ToolDefinition toolDefinition = DEFAULT_DEFINITION;

    public SearchKnowledgeTool(KnowledgeRetriever retriever, int defaultTopK) {
        this.retriever = retriever;
        this.defaultTopK = clampTopK(defaultTopK);
    }

    /** 每次 Agent 执行使用独立实例，目录只供模型选择检索范围，实际权限仍由检索服务校验。 */
    public void setCatalog(List<KnowledgeBaseSummary> catalog) {
        ArrayNode entries = JSON_MAPPER.createArrayNode();
        for (KnowledgeBaseSummary kb : catalog) {
            entries.addObject().put("id", kb.id().toString()).put("name", kb.name())
                    .put("description", kb.description()).put("documentCount", kb.documentCount());
        }
        toolDefinition = entries.isEmpty() ? DEFAULT_DEFINITION : definition(DESCRIPTION
                + "\n可用知识库目录（可传 knowledgeBaseId 限定知识库）：\n" + entries);
    }

    private static ToolDefinition definition(String description) {
        return ToolDefinition.builder().name(NAME).description(description).inputSchema(INPUT_SCHEMA).build();
    }

    @Override
    public String call(String toolInput) {
        return call(toolInput, new ToolContext(Map.of()));
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        UUID userId = extractUserId(toolContext);
        if (userId == null) {
            return errorJson("缺少当前账号上下文，无法检索知识库");
        }
        JsonNode root;
        try {
            root = JSON_MAPPER.readTree(toolInput);
        } catch (JacksonException ex) {
            return errorJson("检索参数不是合法的 JSON：" + ex.getOriginalMessage());
        }
        String query = root.path("query").asString("");
        if (!StringUtils.hasText(query)) {
            return errorJson("参数 query 不能为空");
        }
        UUID knowledgeBaseId = null;
        JsonNode kbNode = root.path("knowledgeBaseId");
        if (!kbNode.isMissingNode() && !kbNode.isNull()) {
            String rawKbId = kbNode.asString("");
            if (StringUtils.hasText(rawKbId)) {
                try {
                    knowledgeBaseId = UUID.fromString(rawKbId.trim());
                } catch (IllegalArgumentException ex) {
                    return errorJson("参数 knowledgeBaseId 不是合法的 UUID：" + rawKbId);
                }
            }
        }
        int topK = defaultTopK;
        JsonNode topKNode = root.path("topK");
        if (topKNode.isIntegralNumber()) {
            topK = clampTopK(topKNode.asInt());
        }
        try {
            List<KnowledgeSearchHit> hits = retriever.search(userId, query.trim(), knowledgeBaseId, topK);
            return formatHits(query.trim(), hits);
        } catch (RuntimeException ex) {
            String reason = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            return errorJson("知识库检索失败：" + reason);
        }
    }

    private static UUID extractUserId(ToolContext toolContext) {
        if (toolContext == null || toolContext.getContext() == null) {
            return null;
        }
        Object account = toolContext.getContext().get(AccountToolContext.TOOL_CONTEXT_KEY);
        if (account instanceof AccountToolContext accountContext) {
            return accountContext.userId();
        }
        return null;
    }

    private static int clampTopK(int requested) {
        if (requested < MIN_TOP_K) {
            return MIN_TOP_K;
        }
        if (requested > MAX_TOP_K) {
            return MAX_TOP_K;
        }
        return requested;
    }

    private static String formatHits(String query, List<KnowledgeSearchHit> hits) {
        List<Map<String, Object>> hitItems = new ArrayList<>(hits.size());
        for (KnowledgeSearchHit hit : hits) {
            List<String> sources = new ArrayList<>(hit.matchSources().size());
            for (KnowledgeMatchSource source : hit.matchSources()) {
                sources.add(source.name());
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("chunkId", hit.chunkId());
            item.put("knowledgeBaseId", hit.knowledgeBaseId().toString());
            item.put("knowledgeBaseName", hit.knowledgeBaseName());
            item.put("documentId", hit.documentId().toString());
            item.put("documentTitle", hit.documentTitle());
            item.put("headingPath", hit.headingPath());
            item.put("content", hit.content());
            item.put("score", hit.score());
            item.put("matchSources", sources);
            hitItems.add(item);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("query", query);
        payload.put("hitCount", hitItems.size());
        payload.put("hits", hitItems);
        return JSON_MAPPER.writeValueAsString(payload);
    }

    private static String errorJson(String message) {
        return JSON_MAPPER.writeValueAsString(Map.of("error", message));
    }
}
