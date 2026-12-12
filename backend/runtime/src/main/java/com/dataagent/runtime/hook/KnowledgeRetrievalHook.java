package com.dataagent.runtime.hook;

import java.util.List;
import java.util.UUID;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.knowledge.KnowledgeContextKeys;
import com.dataagent.model.knowledge.KnowledgeRetriever;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.util.StringUtils;

/** 在每次 Agent 运行入口执行一次初始混合检索，并将临时命中结果写入 businessData，结束后清理。 */
@Slf4j
public final class KnowledgeRetrievalHook implements AgentHook {

    private static final int ORDER = 50;

    private final KnowledgeRetriever retriever;
    private final int initialTopK;

    public KnowledgeRetrievalHook(KnowledgeRetriever retriever, int initialTopK) {
        this.retriever = retriever;
        this.initialTopK = initialTopK;
    }

    @Override
    public String getName() {
        return "knowledge_retrieval";
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public void beforeAgent(AgentState state, AgentRunContext runContext) {
        state.getBusinessData().remove(KnowledgeContextKeys.INITIAL_HITS);
        if (state.pendingQuestion() != null) {
            return;
        }
        UUID userId = extractUserId(runContext);
        if (userId == null) {
            return;
        }
        String query = resolveQuery(state, runContext);
        if (!StringUtils.hasText(query)) {
            return;
        }
        try {
            List<KnowledgeSearchHit> hits = retriever.search(userId, query.trim(), null, initialTopK);
            if (!hits.isEmpty()) {
                state.getBusinessData().put(KnowledgeContextKeys.INITIAL_HITS, List.copyOf(hits));
            }
        } catch (RuntimeException ex) {
            log.warn("BeforeAgent 知识检索失败，已降级跳过：{}", ex.getMessage());
        }
    }

    @Override
    public void afterAgent(AgentState state, AgentRunContext runContext) {
        state.getBusinessData().remove(KnowledgeContextKeys.INITIAL_HITS);
    }

    private static UUID extractUserId(AgentRunContext runContext) {
        Object account = runContext.toolContextValues().get(AccountToolContext.TOOL_CONTEXT_KEY);
        if (account instanceof AccountToolContext accountContext) {
            return accountContext.userId();
        }
        return null;
    }

    private static String resolveQuery(AgentState state, AgentRunContext runContext) {
        Object explicit = runContext.toolContextValues().get(KnowledgeContextKeys.RETRIEVAL_QUERY);
        if (explicit instanceof String explicitQuery && StringUtils.hasText(explicitQuery)) {
            return explicitQuery;
        }
        List<Message> messages = state.messages();
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof UserMessage userMessage && StringUtils.hasText(userMessage.getText())) {
                return userMessage.getText();
            }
        }
        return null;
    }
}
