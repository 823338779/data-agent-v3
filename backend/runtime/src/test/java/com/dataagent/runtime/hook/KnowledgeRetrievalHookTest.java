package com.dataagent.runtime.hook;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.knowledge.KnowledgeContextKeys;
import com.dataagent.model.knowledge.KnowledgeMatchSource;
import com.dataagent.model.knowledge.KnowledgeRetriever;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class KnowledgeRetrievalHookTest {

    @Test
    void retrievesFromLatestUserMessageAndClearsOnAfterAgent() {
        UUID userId = UUID.randomUUID();
        UUID kbId = UUID.randomUUID();
        UUID docId = UUID.randomUUID();
        AtomicReference<String> capturedQuery = new AtomicReference<>();

        KnowledgeRetriever retriever = (uid, query, kb, topK) -> {
            capturedQuery.set(query);
            return List.of(new KnowledgeSearchHit(
                    docId + "#0", kbId, "业务指标库", docId, "GMV 定义", "GMV 定义",
                    "不含退款的成交总额", 0.03, List.of(KnowledgeMatchSource.BM25)));
        };

        KnowledgeRetrievalHook hook = new KnowledgeRetrievalHook(retriever, 5);
        AgentState state = new AgentState(List.of(new UserMessage("帮我查一下 GMV 口径")));
        AgentRunContext context = runContext(userId, Map.of());

        hook.beforeAgent(state, context);
        assertEquals("帮我查一下 GMV 口径", capturedQuery.get());
        assertNotNull(state.getBusinessData().get(KnowledgeContextKeys.INITIAL_HITS));

        hook.afterAgent(state, context);
        assertFalse(state.getBusinessData().containsKey(KnowledgeContextKeys.INITIAL_HITS));
    }

    @Test
    void prefersWorkflowRetrievalQueryFromToolContext() {
        UUID userId = UUID.randomUUID();
        AtomicReference<String> capturedQuery = new AtomicReference<>();

        KnowledgeRetriever retriever = (uid, query, kb, topK) -> {
            capturedQuery.set(query);
            return List.of();
        };

        KnowledgeRetrievalHook hook = new KnowledgeRetrievalHook(retriever, 5);
        AgentState state = new AgentState(List.of(new UserMessage("长模板指令内容...")));
        AgentRunContext context = runContext(userId, Map.of(KnowledgeContextKeys.RETRIEVAL_QUERY, "新增复购率指标模型"));

        hook.beforeAgent(state, context);
        assertEquals("新增复购率指标模型", capturedQuery.get());
    }

    @Test
    void skipsRetrievalWhenResumingPendingQuestion() {
        UUID userId = UUID.randomUUID();
        AtomicInteger callCount = new AtomicInteger();

        KnowledgeRetriever retriever = (uid, query, kb, topK) -> {
            callCount.incrementAndGet();
            return List.of();
        };

        KnowledgeRetrievalHook hook = new KnowledgeRetrievalHook(retriever, 5);
        AgentState state = new AgentState(List.of(new UserMessage("原始问题")));
        PendingQuestion pendingQuestion = new PendingQuestion("call-1", "请确认时间范围", List.of("近7天", "近30天"));
        state.setPendingToolBatch(new PendingToolBatch(pendingQuestion, List.of(), List.of("ask_user"), "run-1", 1));

        hook.beforeAgent(state, runContext(userId, Map.of()));
        assertEquals(0, callCount.get());
        assertNull(state.getBusinessData().get(KnowledgeContextKeys.INITIAL_HITS));
    }

    @Test
    void degradesGracefullyWhenRetrieverThrows() {
        UUID userId = UUID.randomUUID();
        KnowledgeRetriever failing = (uid, query, kb, topK) -> {
            throw new IllegalStateException("ES timeout");
        };

        KnowledgeRetrievalHook hook = new KnowledgeRetrievalHook(failing, 5);
        AgentState state = new AgentState(List.of(new UserMessage("查询净利率")));

        hook.beforeAgent(state, runContext(userId, Map.of()));
        assertFalse(state.getBusinessData().containsKey(KnowledgeContextKeys.INITIAL_HITS));
    }

    private static AgentRunContext runContext(UUID userId, Map<String, Object> extra) {
        java.util.Map<String, Object> values = new java.util.LinkedHashMap<>(extra);
        values.put(AccountToolContext.TOOL_CONTEXT_KEY, new AccountToolContext(userId, "repo", "tok", 1L, null));
        return new AgentRunContext("session-1", "run-1", "runtime-assistant", 0, 0, values);
    }
}
