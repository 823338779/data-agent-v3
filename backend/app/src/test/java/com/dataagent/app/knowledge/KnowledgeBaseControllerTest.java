package com.dataagent.app.knowledge;

import java.util.List;
import java.util.UUID;

import com.dataagent.model.account.AccountPrincipal;
import com.dataagent.model.knowledge.CreateKnowledgeBaseRequest;
import com.dataagent.model.knowledge.KnowledgeBaseSummary;
import com.dataagent.model.knowledge.KnowledgeDocumentDetail;
import com.dataagent.model.knowledge.SaveKnowledgeDocumentRequest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class KnowledgeBaseControllerTest {

    @Test
    void crudEndpointsScopeByAuthenticatedPrincipalAndMapErrors() {
        InMemoryKnowledgePersistence persistence = new InMemoryKnowledgePersistence();
        KnowledgeBaseService service = new KnowledgeBaseService(
                persistence.baseService(),
                persistence.documentService(),
                new MarkdownDocumentChunker(800, 150),
                inputs -> List.of(new float[]{0.1f, 0.2f}),
                new RecordingIndexStore());
        KnowledgeBaseController controller = new KnowledgeBaseController(service);
        KnowledgeExceptionHandler handler = new KnowledgeExceptionHandler();

        AccountPrincipal alice = new AccountPrincipal(UUID.randomUUID(), "alice", "hash");
        AccountPrincipal bob = new AccountPrincipal(UUID.randomUUID(), "bob", "hash");

        ResponseEntity<KnowledgeBaseSummary> created = controller.createKnowledgeBase(
                alice, new CreateKnowledgeBaseRequest("财务口径", "财务相关指标"));
        assertEquals(HttpStatus.CREATED, created.getStatusCode());
        assertNotNull(created.getBody());

        ResponseEntity<KnowledgeDocumentDetail> docResponse = controller.createDocument(
                alice, created.getBody().id(), new SaveKnowledgeDocumentRequest("利润口径", "# 净利润\n\n扣非归母"));
        assertEquals(HttpStatus.CREATED, docResponse.getStatusCode());

        assertThrows(KnowledgeNotFoundException.class,
                () -> controller.listDocuments(bob, created.getBody().id()));

        ResponseEntity<?> notFound = handler.handleNotFound(new KnowledgeNotFoundException("知识库不存在"));
        assertEquals(HttpStatus.NOT_FOUND, notFound.getStatusCode());

        ResponseEntity<?> conflict = handler.handleConflict(new KnowledgeConflictException("知识库名称已存在"));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
    }
}
