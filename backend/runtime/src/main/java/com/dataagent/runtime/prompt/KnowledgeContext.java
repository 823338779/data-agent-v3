package com.dataagent.runtime.prompt;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.knowledge.KnowledgeBaseSummary;
import com.dataagent.model.knowledge.KnowledgeCatalogProvider;
import com.dataagent.model.knowledge.KnowledgeRetriever;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.runtime.hook.Hook;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.tool.knowledge.SearchKnowledgeTool;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.util.JsonHelper;
import org.springframework.core.annotation.Order;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;

/** 检索在一次提问或节点访问开始时执行一次，目录随模型请求刷新。 */
@Slf4j
@RequiredArgsConstructor
@Order(200)
public final class KnowledgeContext implements Hook, ModelInterceptor {
    private static final String INITIAL_HITS = "rag.initialHits";
    private static final JsonHelper JSON_HELPER = new JsonHelper();
    private final KnowledgeRetriever retriever;
    private final KnowledgeCatalogProvider catalogProvider;
    private final int initialTopK;

    @Override
    public void beforeAgent(AgentRunContext context) {
        String query = context.retrievalQuery();
        if (context.answer() != null || !StringUtils.hasText(query)) return;
        try {
            List<KnowledgeSearchHit> hits = retriever.search(context.identity().userId(), query.trim(), null, initialTopK);
            if (!hits.isEmpty()) context.attributes().put(INITIAL_HITS, formatHits(hits));
        } catch (RuntimeException failure) {
            log.warn("知识检索失败，已跳过：{}", failure.getMessage());
        }
    }

    @Override
    public Flux<ChatResponse> interceptModel(AgentRunContext context, Prompt prompt, Function<Prompt, Flux<ChatResponse>> next) {
        String hits = (String) context.attributes().get(INITIAL_HITS);
        String instructions = AgentPrompt.hasTool(prompt, SearchKnowledgeTool.NAME)
                ? formatCatalog(catalog(context.identity().userId())) : "";
        if (hits != null) instructions = instructions.isEmpty() ? hits : instructions + "\n\n" + hits;
        return next.apply(instructions.isEmpty() ? prompt : AgentPrompt.appendInstructions(prompt, instructions));
    }

    private List<KnowledgeBaseSummary> catalog(UUID userId) {
        try {
            return catalogProvider.listCatalog(userId);
        } catch (RuntimeException failure) {
            log.warn("加载知识库目录失败，已跳过目录注入：{}", failure.getMessage());
            return List.of();
        }
    }

    private String formatCatalog(List<KnowledgeBaseSummary> catalog) {
        if (catalog.isEmpty()) return "";
        List<Map<String, Object>> catalogEntries = new ArrayList<>(catalog.size());
        for (KnowledgeBaseSummary kb : catalog) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", kb.id().toString());
            entry.put("name", kb.name());
            entry.put("description", kb.description());
            entry.put("documentCount", kb.documentCount());
            catalogEntries.add(entry);
        }
        return "可用知识库目录：需要查询业务口径、指标定义或内部规范时，可调用 search_knowledge 工具（可选传 knowledgeBaseId 限定知识库）。\n"
                + JSON_HELPER.toJson(catalogEntries);
    }

    private String formatHits(List<KnowledgeSearchHit> initialHits) {
        StringBuilder section = new StringBuilder();
        section.append("以下为本轮开始时基于用户问题自动检索到的相关知识片段（仅供参考，若信息不足可继续调用 search_knowledge 补充检索）：");
        for (int i = 0; i < initialHits.size(); i++) {
            KnowledgeSearchHit hit = initialHits.get(i);
            section.append("\n[").append(i + 1).append("] 知识库：").append(hit.knowledgeBaseName())
                    .append(" | 文档：").append(hit.documentTitle());
            if (StringUtils.hasText(hit.headingPath())) {
                section.append(" | 章节：").append(hit.headingPath());
            }
            section.append("\n").append(hit.content());
        }
        return section.toString();
    }
}
