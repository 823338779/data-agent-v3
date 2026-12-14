package com.dataagent.runtime.hookImpl;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.knowledge.KnowledgeCatalogProvider;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.runtime.hook.Hook;
import com.dataagent.tool.knowledge.SearchKnowledgeTool;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** 为 search_knowledge 的 knowledgeBaseId 参数提供当前账号的知识库目录和可选 ID。 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "app.rag", name = "enabled", havingValue = "true", matchIfMissing = true)
@Order(200)
@RequiredArgsConstructor
public final class KnowledgeContextHook implements Hook {
    private final KnowledgeCatalogProvider catalogProvider;

    @Override
    public void beforeAgent(AccountIdentity identity, String sessionId, Map<String, AgentTool> tools,
            UserAnswer answer, Map<String, Object> attributes) {
        if (tools.get(SearchKnowledgeTool.NAME) instanceof SearchKnowledgeTool search) {
            try {
                search.setCatalog(catalogProvider.listCatalog(identity.userId()));
            } catch (RuntimeException failure) {
                log.warn("加载知识库目录失败，沿用基础参数定义：{}", failure.getMessage());
            }
        }
    }
}
