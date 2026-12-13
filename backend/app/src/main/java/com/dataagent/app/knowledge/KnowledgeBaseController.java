package com.dataagent.app.knowledge;

import java.util.List;
import java.util.UUID;

import com.dataagent.model.account.AccountPrincipal;
import com.dataagent.model.knowledge.CreateKnowledgeBaseRequest;
import com.dataagent.model.knowledge.KnowledgeBaseSummary;
import com.dataagent.model.knowledge.KnowledgeDocumentDetail;
import com.dataagent.model.knowledge.KnowledgeDocumentSummary;
import com.dataagent.model.knowledge.SaveKnowledgeDocumentRequest;
import com.dataagent.model.knowledge.UpdateKnowledgeBaseRequest;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 知识库与 Markdown 文档 HTTP 接口，所有操作按已认证账号隔离。 */
@RestController
@ConditionalOnProperty(prefix = "app.rag", name = "enabled", havingValue = "true", matchIfMissing = true)
public class KnowledgeBaseController {

    private final KnowledgeBaseService knowledgeBaseService;

    public KnowledgeBaseController(KnowledgeBaseService knowledgeBaseService) {
        this.knowledgeBaseService = knowledgeBaseService;
    }

    /** 查询当前登录账号的知识库列表，每个知识库附带文档总数。 */
    @GetMapping("/api/knowledge-bases")
    // Spring Security 从当前登录会话的认证信息中注入账号。
    public List<KnowledgeBaseSummary> listKnowledgeBases(@AuthenticationPrincipal AccountPrincipal principal) {
        // 用已认证的用户 ID 限定查询范围，直接返回该账号的知识库摘要列表。
        return knowledgeBaseService.listKnowledgeBases(principal.userId());
    }

    @PostMapping("/api/knowledge-bases")
    public ResponseEntity<KnowledgeBaseSummary> createKnowledgeBase(
            @AuthenticationPrincipal AccountPrincipal principal,
            @Valid @RequestBody CreateKnowledgeBaseRequest request) {
        KnowledgeBaseSummary summary = knowledgeBaseService.createKnowledgeBase(principal.userId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(summary);
    }

    @PutMapping("/api/knowledge-bases/{kbId}")
    public KnowledgeBaseSummary updateKnowledgeBase(
            @AuthenticationPrincipal AccountPrincipal principal,
            @PathVariable UUID kbId,
            @Valid @RequestBody UpdateKnowledgeBaseRequest request) {
        return knowledgeBaseService.updateKnowledgeBase(principal.userId(), kbId, request);
    }

    @DeleteMapping("/api/knowledge-bases/{kbId}")
    public ResponseEntity<Void> deleteKnowledgeBase(
            @AuthenticationPrincipal AccountPrincipal principal,
            @PathVariable UUID kbId) {
        knowledgeBaseService.deleteKnowledgeBase(principal.userId(), kbId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/knowledge-bases/{kbId}/documents")
    public List<KnowledgeDocumentSummary> listDocuments(
            @AuthenticationPrincipal AccountPrincipal principal,
            @PathVariable UUID kbId) {
        return knowledgeBaseService.listDocuments(principal.userId(), kbId);
    }

    @GetMapping("/api/knowledge-bases/{kbId}/documents/{docId}")
    public KnowledgeDocumentDetail getDocument(
            @AuthenticationPrincipal AccountPrincipal principal,
            @PathVariable UUID kbId,
            @PathVariable UUID docId) {
        return knowledgeBaseService.getDocument(principal.userId(), kbId, docId);
    }

    @PostMapping("/api/knowledge-bases/{kbId}/documents")
    public ResponseEntity<KnowledgeDocumentDetail> createDocument(
            @AuthenticationPrincipal AccountPrincipal principal,
            @PathVariable UUID kbId,
            @Valid @RequestBody SaveKnowledgeDocumentRequest request) {
        KnowledgeDocumentDetail detail = knowledgeBaseService.createDocument(principal.userId(), kbId, request);
        return ResponseEntity.status(HttpStatus.CREATED).body(detail);
    }

    @PutMapping("/api/knowledge-bases/{kbId}/documents/{docId}")
    public KnowledgeDocumentDetail updateDocument(
            @AuthenticationPrincipal AccountPrincipal principal,
            @PathVariable UUID kbId,
            @PathVariable UUID docId,
            @Valid @RequestBody SaveKnowledgeDocumentRequest request) {
        return knowledgeBaseService.updateDocument(principal.userId(), kbId, docId, request);
    }

    @DeleteMapping("/api/knowledge-bases/{kbId}/documents/{docId}")
    public ResponseEntity<Void> deleteDocument(
            @AuthenticationPrincipal AccountPrincipal principal,
            @PathVariable UUID kbId,
            @PathVariable UUID docId) {
        knowledgeBaseService.deleteDocument(principal.userId(), kbId, docId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/knowledge-bases/{kbId}/documents/{docId}/reindex")
    public KnowledgeDocumentDetail reindexDocument(
            @AuthenticationPrincipal AccountPrincipal principal,
            @PathVariable UUID kbId,
            @PathVariable UUID docId) {
        return knowledgeBaseService.reindexDocument(principal.userId(), kbId, docId);
    }
}
