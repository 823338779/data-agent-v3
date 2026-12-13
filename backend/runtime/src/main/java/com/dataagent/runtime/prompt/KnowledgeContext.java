package com.dataagent.runtime.prompt;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.knowledge.KnowledgeCatalogProvider;
import com.dataagent.model.knowledge.KnowledgeRetriever;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.runtime.hook.Hook;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.tool.knowledge.SearchKnowledgeTool;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;

/** knowledgeBaseId 参数携带当前账号的知识库目录和可选 ID。自动检索的片段仅用于本次访问的推理。 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "app.rag", name = "enabled", havingValue = "true", matchIfMissing = true)
@Order(200)
public final class KnowledgeContext implements Hook, ModelInterceptor {
    private static final String INITIAL_HITS = "rag.initialHits";
    private final KnowledgeRetriever retriever;
    private final KnowledgeCatalogProvider catalogProvider;
    private final int initialTopK;

    public KnowledgeContext(KnowledgeRetriever retriever, KnowledgeCatalogProvider catalogProvider,
            @Value("${app.rag.retrieval.before-agent-top-k:5}") int initialTopK) {
        this.retriever = retriever;
        this.catalogProvider = catalogProvider;
        this.initialTopK = initialTopK;
    }

    @Override
    public void beforeAgent(AccountIdentity identity, String sessionId, Map<String, AgentTool> tools,
            String agentInput, UserAnswer answer, Map<String, Object> attributes) {
        if (tools.get(SearchKnowledgeTool.NAME) instanceof SearchKnowledgeTool search) {
            try {
                search.setCatalog(catalogProvider.listCatalog(identity.userId()));
            } catch (RuntimeException failure) {
                log.warn("加载知识库目录失败，沿用基础参数定义：{}", failure.getMessage());
            }
        }

        if (answer != null || !StringUtils.hasText(agentInput)) return;
        try {
            List<KnowledgeSearchHit> hits = retriever.search(identity.userId(),
                    agentInput.trim(), null, initialTopK);
            if (!hits.isEmpty()) attributes.put(INITIAL_HITS, formatHits(hits));
        } catch (RuntimeException failure) {
            log.warn("知识检索失败，已跳过：{}", failure.getMessage());
        }
    }

    @Override
    public Flux<ChatResponse> interceptModel(AccountIdentity identity, AgentState state, Map<String, AgentTool> tools,
            Map<String, Object> attributes, Prompt prompt, Function<Prompt, Flux<ChatResponse>> next) {
        String hits = (String) attributes.get(INITIAL_HITS);
        return next.apply(hits == null ? prompt : AgentPrompt.appendInstructions(prompt, hits));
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
