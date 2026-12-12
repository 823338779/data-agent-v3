package com.dataagent.runtime.interceptor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.knowledge.KnowledgeBaseSummary;
import com.dataagent.model.knowledge.KnowledgeCatalogProvider;
import com.dataagent.model.knowledge.KnowledgeContextKeys;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.runtime.agent.ModelCallHandler;
import com.dataagent.runtime.agent.ModelRequest;
import com.dataagent.tool.knowledge.SearchKnowledgeTool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.util.JsonHelper;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;

/** 按请求动态向系统指令注入知识库目录与 BeforeAgent 初始召回结果，不修改持久化的会话消息。 */
@Slf4j
public final class KnowledgeContextInterceptor implements ModelInterceptor {

    private static final JsonHelper JSON_HELPER = new JsonHelper();
    private final KnowledgeCatalogProvider catalogProvider;

    public KnowledgeContextInterceptor(KnowledgeCatalogProvider catalogProvider) {
        this.catalogProvider = catalogProvider;
    }

    @Override
    public String getName() {
        return "knowledge_context";
    }

    @Override
    public Flux<ChatResponse> interceptModel(ModelRequest request, ModelCallHandler next) {
        boolean hasSearchTool = hasSearchKnowledgeTool(request);
        List<KnowledgeSearchHit> initialHits = extractInitialHits(request);
        List<KnowledgeBaseSummary> catalog = List.of();
        if (hasSearchTool) {
            UUID userId = extractUserId(request);
            if (userId != null) {
                try {
                    catalog = catalogProvider.listCatalog(userId);
                } catch (RuntimeException ex) {
                    log.warn("加载知识库目录失败，已跳过目录注入：{}", ex.getMessage());
                }
            }
        }
        if (catalog.isEmpty() && initialHits.isEmpty()) {
            return next.call(request);
        }
        StringBuilder section = new StringBuilder();
        if (!catalog.isEmpty()) {
            List<Map<String, Object>> catalogEntries = new ArrayList<>(catalog.size());
            for (KnowledgeBaseSummary kb : catalog) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("id", kb.id().toString());
                entry.put("name", kb.name());
                entry.put("description", kb.description());
                entry.put("documentCount", kb.documentCount());
                catalogEntries.add(entry);
            }
            section.append("可用知识库目录：需要查询业务口径、指标定义或内部规范时，可调用 search_knowledge 工具（可选传 knowledgeBaseId 限定知识库）。\n");
            section.append(JSON_HELPER.toJson(catalogEntries));
        }
        if (!initialHits.isEmpty()) {
            if (!section.isEmpty()) {
                section.append("\n\n");
            }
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
        }
        SystemMessage systemMessage = request.getSystemMessage();
        String injected = section.toString();
        SystemMessage enhanced = systemMessage == null
                ? new SystemMessage(injected)
                : systemMessage.mutate().text(systemMessage.getText() + "\n\n" + injected).build();
        return next.call(ModelRequest.builder(request).systemMessage(enhanced).build());
    }

    private static boolean hasSearchKnowledgeTool(ModelRequest request) {
        List<ToolCallback> callbacks = request.getOptions() == null ? null : request.getOptions().getToolCallbacks();
        if (callbacks == null) {
            return false;
        }
        for (ToolCallback tool : callbacks) {
            if (SearchKnowledgeTool.NAME.equals(tool.getToolDefinition().name())) {
                return true;
            }
        }
        return false;
    }

    private static UUID extractUserId(ModelRequest request) {
        if (request.getRunContext() == null) {
            return null;
        }
        Object account = request.getRunContext().toolContextValues().get(AccountToolContext.TOOL_CONTEXT_KEY);
        if (account instanceof AccountToolContext accountContext) {
            return accountContext.userId();
        }
        return null;
    }

    private static List<KnowledgeSearchHit> extractInitialHits(ModelRequest request) {
        Map<String, Object> businessData = request.getBusinessData();
        if (businessData == null) {
            return List.of();
        }
        Object raw = businessData.get(KnowledgeContextKeys.INITIAL_HITS);
        if (!(raw instanceof List<?> items) || items.isEmpty()) {
            return List.of();
        }
        List<KnowledgeSearchHit> hits = new ArrayList<>(items.size());
        for (Object item : items) {
            if (item instanceof KnowledgeSearchHit hit) {
                hits.add(hit);
            }
        }
        return hits;
    }
}
