package com.dataagent.app.knowledge;

import com.dataagent.app.config.RagProperties;
import com.dataagent.model.account.AccountPrincipal;
import com.dataagent.model.knowledge.KnowledgeRetrievalReport;
import com.dataagent.model.knowledge.KnowledgeRetrievalTestRequest;
import com.openai.errors.OpenAIIoException;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.rag", name = "enabled", havingValue = "true", matchIfMissing = true)
public class KnowledgeRetrievalTestController {
    private final HybridKnowledgeRetriever retriever;
    private final RagProperties properties;

    @PostMapping("/api/knowledge-bases/retrieval-test")
    public KnowledgeRetrievalReport test(@AuthenticationPrincipal AccountPrincipal principal,
            @Valid @RequestBody KnowledgeRetrievalTestRequest request) {
        try {
            return retriever.preview(principal.userId(), request.query(), request.knowledgeBaseId(),
                    properties.getRetrieval().getBeforeAgentTopK());
        } catch (IllegalStateException failure) {
            String message = failure.getCause() instanceof OpenAIIoException
                    ? "Embedding 服务连接失败或超时，请稍后重试。"
                    : "检索失败，请检查 Embedding 服务和 Elasticsearch 是否可用。";
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message, failure);
        }
    }
}
