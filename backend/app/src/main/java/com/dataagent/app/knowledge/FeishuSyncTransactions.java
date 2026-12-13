package com.dataagent.app.knowledge;

import com.dataagent.model.knowledge.FeishuDocumentRef;
import com.dataagent.model.knowledge.KnowledgeDocumentDetail;
import com.dataagent.model.knowledge.KnowledgeIndexStatus;
import com.dataagent.model.knowledge.KnowledgeSyncOutcome;
import com.dataagent.model.knowledge.KnowledgeSyncTarget;
import com.dataagent.persistence.entity.KnowledgeBaseEntity;
import com.dataagent.persistence.entity.KnowledgeDocumentEntity;
import com.dataagent.persistence.entity.KnowledgeDocumentSourceEntity;
import com.dataagent.persistence.service.KnowledgeBasePersistenceService;
import com.dataagent.persistence.service.KnowledgeDocumentPersistenceService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnProperty(prefix = "app.rag", name = "enabled", havingValue = "true", matchIfMissing = true)
public class FeishuSyncTransactions {
    private final KnowledgeBasePersistenceService bases;
    private final KnowledgeDocumentPersistenceService documents;
    private final KnowledgeBaseService library;
    private final FeishuDocumentClient client;

    public FeishuSyncTransactions(KnowledgeBasePersistenceService bases, KnowledgeDocumentPersistenceService documents,
            KnowledgeBaseService library, FeishuDocumentClient client) {
        this.bases = bases;
        this.documents = documents;
        this.library = library;
        this.client = client;
    }

    @Transactional
    public KnowledgeSyncTarget create(KnowledgeDocumentEntity doc, FeishuDocumentRef ref) {
        bases.lockOwned(doc.getKnowledgeBaseId(), doc.getUserId())
                .orElseThrow(() -> new KnowledgeNotFoundException("知识库不存在。"));
        documents.insert(doc);
        documents.insertSource(new KnowledgeDocumentSourceEntity(doc.getId(), doc.getKnowledgeBaseId(),
                "FEISHU", ref.documentId(), ref.url(), null));
        return new KnowledgeSyncTarget(doc.getUserId(), doc.getKnowledgeBaseId(), doc.getId());
    }

    /** 读取失败只提交来源错误，保留最后成功导入的正文和索引。 */
    @Transactional(noRollbackFor = FeishuReadException.class)
    public KnowledgeSyncOutcome refresh(KnowledgeSyncTarget target) {
        KnowledgeDocumentSourceEntity source = documents.lockSource(target, true).orElseThrow(() -> {
            library.requireKnowledgeBase(target.userId(), target.knowledgeBaseId());
            library.requireDocument(target.userId(), target.knowledgeBaseId(), target.documentId());
            return new KnowledgeConflictException("手写文档不支持飞书同步。");
        });
        KnowledgeDocumentEntity doc = library.requireDocument(target.userId(), target.knowledgeBaseId(), target.documentId());
        KnowledgeSyncOutcome outcome;
        try {
            String markdown = client.readMarkdown(source.externalId());
            if (KnowledgeBaseService.sha256Hex(markdown).equals(doc.getContentHash())) {
                outcome = KnowledgeIndexStatus.INDEXED.name().equals(doc.getIndexStatus())
                        ? KnowledgeSyncOutcome.UNCHANGED : KnowledgeSyncOutcome.REINDEXED;
            } else {
                library.setPendingContent(doc, client.readTitle(source.externalId()), markdown);
                documents.update(doc);
                outcome = KnowledgeSyncOutcome.UPDATED;
            }
        } catch (FeishuReadException failure) {
            if (!failure.getMessage().equals(source.readError())) {
                documents.updateReadError(target, failure.getMessage());
            }
            throw failure;
        }
        if (source.readError() != null) {
            documents.updateReadError(target, null);
        }
        return outcome;
    }

    /** 两次提交之间可能已被删除、再次更新或完成索引，锁定后以当前版本为准。 */
    @Transactional
    public KnowledgeDocumentDetail indexCurrent(KnowledgeSyncTarget target) {
        documents.lockSource(target, false).orElseThrow(() -> new KnowledgeNotFoundException("文档不存在。"));
        KnowledgeBaseEntity base = library.requireKnowledgeBase(target.userId(), target.knowledgeBaseId());
        KnowledgeDocumentEntity doc = library.requireDocument(target.userId(), target.knowledgeBaseId(), target.documentId());
        if (KnowledgeIndexStatus.INDEXED.name().equals(doc.getIndexStatus())) {
            return library.getDocument(target.userId(), target.knowledgeBaseId(), target.documentId());
        }
        return library.syncDocumentToElasticsearch(base, doc);
    }
}
