package com.dataagent.app.knowledge;

import com.dataagent.model.account.AccountPrincipal;
import com.dataagent.model.knowledge.BindFeishuDocumentRequest;
import com.dataagent.model.knowledge.CreateKnowledgeBaseRequest;
import com.dataagent.model.knowledge.KnowledgeDocumentDetail;
import com.dataagent.model.knowledge.KnowledgeIndexStatus;
import com.dataagent.model.knowledge.KnowledgeSyncOutcome;
import com.dataagent.model.knowledge.SaveKnowledgeDocumentRequest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.*;

class FeishuKnowledgeControllerTest {
    private final InMemoryKnowledgePersistence db = new InMemoryKnowledgePersistence();
    private final TestFeishuDocumentClient client = new TestFeishuDocumentClient();
    private final RecordingIndexStore index = new RecordingIndexStore();
    private final KnowledgeBaseService library = new KnowledgeBaseService(db.baseService(), db.documentService(),
            new MarkdownDocumentChunker(800, 150), inputs -> List.of(new float[]{1}), index);
    private final FeishuKnowledgeController controller = new FeishuKnowledgeController(new FeishuKnowledgeService(
            library, client, new FeishuSyncTransactions(db.baseService(), db.documentService(), library, client)));
    private final AccountPrincipal alice = new AccountPrincipal(UUID.randomUUID(), "alice", "hash");
    private final UUID kb = library.createKnowledgeBase(alice.userId(), new CreateKnowledgeBaseRequest("指标", "")).id();
    private final BindFeishuDocumentRequest request = new BindFeishuDocumentRequest("https://test.feishu.cn/docx/docA");

    @Test void bindsAndSyncsAsPrincipal() {
        ResponseEntity<KnowledgeDocumentDetail> response = controller.bind(alice, kb, request);
        assertEquals(HttpStatus.CREATED, response.getStatusCode());
        UUID id = response.getBody().id();
        assertEquals(KnowledgeSyncOutcome.UNCHANGED, controller.sync(alice, kb, id).outcome());
        assertEquals(2, client.reads.get());
    }

    @Test void returnsStoredDocumentEvenIfIndexingFailed() {
        index.failReplacement = true;
        ResponseEntity<KnowledgeDocumentDetail> response = controller.bind(alice, kb, request);
        assertEquals(HttpStatus.CREATED, response.getStatusCode());
        assertEquals(KnowledgeIndexStatus.FAILED, response.getBody().indexStatus());
        assertEquals(KnowledgeSyncOutcome.INDEX_FAILED, controller.sync(alice, kb, response.getBody().id()).outcome());
    }

    @Test void deniesForeignOrManualTargetsBeforeReading() {
        AccountPrincipal bob = new AccountPrincipal(UUID.randomUUID(), "bob", "hash");
        UUID id = library.createDocument(alice.userId(), kb, new SaveKnowledgeDocumentRequest("手写", "原文")).id();
        UUID other = library.createKnowledgeBase(alice.userId(), new CreateKnowledgeBaseRequest("另一个库", "")).id();
        assertThrows(KnowledgeNotFoundException.class, () -> controller.bind(bob, kb, request));
        assertThrows(KnowledgeNotFoundException.class, () -> controller.sync(bob, kb, id));
        assertThrows(KnowledgeNotFoundException.class, () -> controller.sync(alice, other, id));
        assertThrows(KnowledgeConflictException.class, () -> controller.sync(alice, kb, id));
        library.deleteDocument(alice.userId(), kb, id);
        assertThrows(KnowledgeNotFoundException.class, () -> controller.sync(alice, kb, id));
        assertEquals(0, client.reads.get());
    }

    @Test void upstreamFailureKeepsLogin() {
        KnowledgeExceptionHandler handler = new KnowledgeExceptionHandler();
        client.failure = new FeishuReadException("FEISHU_AUTH_FAILED", "凭证失效");
        FeishuReadException error = assertThrows(FeishuReadException.class, () -> controller.bind(alice, kb, request));
        assertEquals(HttpStatus.BAD_GATEWAY, handler.handleFeishu(error).getStatusCode());
        assertEquals("FEISHU_AUTH_FAILED", handler.handleFeishu(error).getBody().get("code"));
        assertEquals(403, handler.handleFeishu(new FeishuReadException("FEISHU_FORBIDDEN", "无权限")).getStatusCode().value());
        assertEquals(503, handler.handleFeishu(new FeishuReadException("FEISHU_NOT_CONFIGURED", "未配置")).getStatusCode().value());
        assertEquals(400, handler.handleFeishu(new FeishuReadException("FEISHU_INVALID_LINK", "链接无效")).getStatusCode().value());
    }
}
