package com.dataagent.runtime.interceptor;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.knowledge.KnowledgeBaseSummary;
import com.dataagent.model.knowledge.KnowledgeCatalogProvider;
import com.dataagent.model.knowledge.KnowledgeContextKeys;
import com.dataagent.model.knowledge.KnowledgeMatchSource;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.runtime.agent.ModelRequest;
import com.dataagent.runtime.agent.NamedStubToolCallback;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KnowledgeContextInterceptorTest {

    @Test
    void injectsCatalogAndInitialHitsWithoutMutatingMessages() {
        UUID userId = UUID.randomUUID();
        UUID kbId = UUID.randomUUID();
        UUID docId = UUID.randomUUID();
        KnowledgeCatalogProvider catalogProvider = uid -> List.of(
                new KnowledgeBaseSummary(kbId, "财务口径", "利润与收入指标说明", 2, Instant.now()));
        KnowledgeContextInterceptor interceptor = new KnowledgeContextInterceptor(catalogProvider);

        KnowledgeSearchHit hit = new KnowledgeSearchHit(
                docId + "#0", kbId, "财务口径", docId, "净利润", "净利润 > 扣非",
                "扣非归母净利润口径说明", 0.032, List.of(KnowledgeMatchSource.BM25, KnowledgeMatchSource.VECTOR));

        List<Message> originalMessages = List.of(new UserMessage("查净利润"));
        ModelRequest request = ModelRequest.builder()
                .systemMessage(new SystemMessage("基础系统提示词"))
                .messages(originalMessages)
                .options(ToolCallingChatOptions.builder()
                        .toolCallbacks(List.of(new NamedStubToolCallback("search_knowledge")))
                        .build())
                .runContext(runContext(userId))
                .businessData(Map.of(KnowledgeContextKeys.INITIAL_HITS, List.of(hit)))
                .build();

        AtomicReference<ModelRequest> forwarded = new AtomicReference<>();
        interceptor.interceptModel(request, nextReq -> {
            forwarded.set(nextReq);
            return Flux.empty();
        }).blockLast();

        String enhanced = forwarded.get().getSystemMessage().getText();
        assertTrue(enhanced.contains("基础系统提示词"));
        assertTrue(enhanced.contains("财务口径"));
        assertTrue(enhanced.contains("扣非归母净利润口径说明"));
        assertEquals(1, forwarded.get().getMessages().size());
        assertEquals("查净利润", forwarded.get().getMessages().get(0).getText());
    }

    @Test
    void passesThroughWhenNoCatalogAndNoInitialHits() {
        UUID userId = UUID.randomUUID();
        KnowledgeContextInterceptor interceptor = new KnowledgeContextInterceptor(uid -> List.of());

        ModelRequest request = ModelRequest.builder()
                .systemMessage(new SystemMessage("基础系统提示词"))
                .messages(List.of(new UserMessage("你好")))
                .options(ToolCallingChatOptions.builder()
                        .toolCallbacks(List.of(new NamedStubToolCallback("search_knowledge")))
                        .build())
                .runContext(runContext(userId))
                .businessData(Map.of())
                .build();

        AtomicReference<ModelRequest> forwarded = new AtomicReference<>();
        interceptor.interceptModel(request, nextReq -> {
            forwarded.set(nextReq);
            return Flux.empty();
        }).blockLast();

        assertEquals("基础系统提示词", forwarded.get().getSystemMessage().getText());
    }

    private static AgentRunContext runContext(UUID userId) {
        return new AgentRunContext("session-1", "run-1", "runtime-assistant", 1, 0,
                Map.of(AccountToolContext.TOOL_CONTEXT_KEY, new AccountToolContext(userId, "repo", "tok", 1L, null)));
    }
}
