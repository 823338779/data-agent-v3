package com.dataagent.app.knowledge;

import com.dataagent.model.knowledge.CreateKnowledgeBaseRequest;
import com.dataagent.model.knowledge.KnowledgeDocumentDetail;
import com.dataagent.model.knowledge.KnowledgeIndexStatus;
import com.dataagent.model.knowledge.KnowledgeSyncResult;
import com.dataagent.model.knowledge.KnowledgeSyncTarget;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static com.dataagent.model.knowledge.KnowledgeSyncOutcome.*;
import static org.junit.jupiter.api.Assertions.*;

class FeishuKnowledgeServiceTest {
    private final UUID user = UUID.randomUUID();
    private final InMemoryKnowledgePersistence db = new InMemoryKnowledgePersistence();
    private final TestFeishuDocumentClient client = new TestFeishuDocumentClient();
    private final RecordingIndexStore index = new RecordingIndexStore();
    private int embeddings;
    private boolean failEmbedding;
    private final KnowledgeBaseService library = new KnowledgeBaseService(db.baseService(), db.documentService(),
            new MarkdownDocumentChunker(800, 150), inputs -> {
                embeddings++;
                if (failEmbedding) {
                    throw new IllegalStateException("向量服务不可用");
                }
                return inputs.stream().map(input -> new float[]{1}).toList();
            }, index);
    private final UUID kb = library.createKnowledgeBase(user, new CreateKnowledgeBaseRequest("指标", "")).id();
    private final FeishuKnowledgeService service = new FeishuKnowledgeService(library, client,
            new FeishuSyncTransactions(db.baseService(), db.documentService(), library, client));

    private KnowledgeDocumentDetail bind() {
        return service.bind(user, kb, "https://test.feishu.cn/docx/docA");
    }

    private KnowledgeSyncResult sync(KnowledgeDocumentDetail doc) {
        return service.sync(new KnowledgeSyncTarget(user, kb, doc.id()));
    }

    @Test void skipsHealthyCopy() {
        KnowledgeDocumentDetail doc = bind();
        assertEquals("FEISHU", doc.source().type());
        assertEquals(client.content, doc.content());
        assertEquals(1, doc.chunkCount());
        assertEquals(KnowledgeBaseService.sha256Hex(doc.content()), index.lastChunks.get(0).contentHash());
        KnowledgeSyncResult result = sync(doc);
        assertEquals(UNCHANGED, result.outcome());
        assertEquals(doc, result.document());
        assertEquals(2, client.reads.get());
        assertEquals(1, client.titleReads);
        assertEquals(1, embeddings);
        assertEquals(1, index.replacedCount);
        assertEquals(0, db.documentService().contentUpdates);
    }

    @Test void upgradesPlainCopyToMarkdownOnceAndIndexesHeadingPaths() {
        client.content = "指标\n交易额\n不含退款\n";
        KnowledgeDocumentDetail original = bind();
        client.content = "# 指标\n\n## 交易额\n\n- **不含退款**\n";
        KnowledgeSyncResult updated = sync(original);
        assertEquals(UPDATED, updated.outcome());
        assertEquals(original.id(), updated.document().id());
        assertEquals(client.content, library.getDocument(user, kb, original.id()).content());
        assertEquals(2, updated.document().chunkCount());
        assertEquals("指标 > 交易额", index.lastChunks.get(1).headingPath());
        assertEquals("## 交易额\n\n- **不含退款**", index.lastChunks.get(1).content());
        assertEquals(KnowledgeBaseService.sha256Hex(client.content), index.lastChunks.get(1).contentHash());

        assertEquals(UNCHANGED, sync(original).outcome());
        assertEquals(1, db.documentService().contentUpdates);
        assertEquals(2, embeddings);
        assertEquals(2, index.replacedCount);
    }

    @Test void replacesShorterAndEmptyText() {
        KnowledgeDocumentDetail original = bind();
        client.content = "新";
        KnowledgeSyncResult updated = sync(original);
        assertEquals(UPDATED, updated.outcome());
        assertEquals(original.id(), updated.document().id());
        assertEquals("新", index.lastChunks.get(0).content());
        client.content = "";
        KnowledgeDocumentDetail empty = sync(original).document();
        assertEquals("", empty.content());
        assertEquals(0, empty.chunkCount());
        assertTrue(index.lastChunks.isEmpty());
        assertEquals(2, embeddings);
        assertEquals(3, index.replacedCount);
        assertEquals(1, library.listDocuments(user, kb).size());
    }

    @Test void keepsLastCopyOnReadFailure() {
        KnowledgeDocumentDetail doc = bind();
        client.failure = new FeishuReadException("FEISHU_FORBIDDEN", "无权限");
        assertThrows(FeishuReadException.class, () -> sync(doc));
        KnowledgeDocumentDetail old = library.getDocument(user, kb, doc.id());
        assertEquals("无权限", old.source().readError());
        assertEquals(doc.content(), old.content());
        assertEquals(doc.indexedAt(), old.indexedAt());
        client.failure = null;
        assertEquals(doc, sync(doc).document());
        assertEquals(1, index.replacedCount);
    }

    @Test void repairsFailedOrPendingCopy() {
        failEmbedding = true;
        KnowledgeDocumentDetail doc = bind();
        assertEquals(KnowledgeIndexStatus.FAILED, doc.indexStatus());
        assertNull(doc.indexedAt());
        failEmbedding = false;
        KnowledgeDocumentDetail repaired = sync(doc).document();
        assertEquals(KnowledgeIndexStatus.INDEXED, repaired.indexStatus());
        client.content = "新正文";
        index.failReplacement = true;
        KnowledgeSyncResult failed = sync(doc);
        assertEquals(INDEX_FAILED, failed.outcome());
        assertEquals(repaired.indexedAt(), failed.document().indexedAt());
        assertEquals("新正文", failed.document().content());
        index.failReplacement = false;
        assertEquals(REINDEXED, sync(doc).outcome());
        db.docs.get(doc.id()).setIndexStatus("PENDING");
        assertEquals(REINDEXED, sync(doc).outcome());
        assertEquals(1, db.documentService().contentUpdates);
        assertEquals(2, client.titleReads);
    }
}
