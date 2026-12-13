package com.dataagent.app.knowledge;

import com.dataagent.model.account.AccountPrincipal;
import com.dataagent.model.knowledge.BindFeishuDocumentRequest;
import com.dataagent.model.knowledge.KnowledgeDocumentDetail;
import com.dataagent.model.knowledge.KnowledgeSyncResult;
import com.dataagent.model.knowledge.KnowledgeSyncTarget;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/knowledge-bases/{kbId}/documents")
@ConditionalOnProperty(prefix = "app.rag", name = "enabled", havingValue = "true", matchIfMissing = true)
public class FeishuKnowledgeController {
    private final FeishuKnowledgeService service;

    public FeishuKnowledgeController(FeishuKnowledgeService service) {
        this.service = service;
    }

    @PostMapping("/feishu")
    public ResponseEntity<KnowledgeDocumentDetail> bind(@AuthenticationPrincipal AccountPrincipal principal,
            @PathVariable UUID kbId, @Valid @RequestBody BindFeishuDocumentRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.bind(principal.userId(), kbId, request.url()));
    }

    @PostMapping("/{docId}/sync")
    public KnowledgeSyncResult sync(@AuthenticationPrincipal AccountPrincipal principal,
            @PathVariable UUID kbId, @PathVariable UUID docId) {
        return service.sync(new KnowledgeSyncTarget(principal.userId(), kbId, docId));
    }
}
