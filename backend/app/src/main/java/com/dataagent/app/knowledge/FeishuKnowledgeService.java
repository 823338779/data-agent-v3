package com.dataagent.app.knowledge;

import com.dataagent.model.knowledge.FeishuDocumentRef;
import com.dataagent.model.knowledge.KnowledgeDocumentDetail;
import com.dataagent.model.knowledge.KnowledgeIndexStatus;
import com.dataagent.model.knowledge.KnowledgeSyncOutcome;
import com.dataagent.model.knowledge.KnowledgeSyncResult;
import com.dataagent.model.knowledge.KnowledgeSyncTarget;
import com.dataagent.persistence.entity.KnowledgeDocumentEntity;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;

/** 正文先提交，索引失败后可根据同一份正文恢复。 */
@Service
@ConditionalOnProperty(prefix = "app.rag", name = "enabled", havingValue = "true", matchIfMissing = true)
public class FeishuKnowledgeService {
    private final KnowledgeBaseService library;
    private final FeishuDocumentClient client;
    private final FeishuSyncTransactions transactions;

    public FeishuKnowledgeService(KnowledgeBaseService library, FeishuDocumentClient client,
            FeishuSyncTransactions transactions) {
        this.library = library;
        this.client = client;
        this.transactions = transactions;
    }

    public KnowledgeDocumentDetail bind(UUID userId, UUID kbId, String url) {
        library.requireKnowledgeBase(userId, kbId);
        FeishuDocumentRef ref = client.resolve(url);
        String markdown = client.readMarkdown(ref.documentId());
        KnowledgeDocumentEntity doc = library.newDocument(userId, kbId, client.readTitle(ref.documentId()), markdown);
        KnowledgeSyncTarget target;
        try {
            target = transactions.create(doc, ref);
        } catch (DuplicateKeyException duplicate) {
            throw new KnowledgeConflictException("该飞书文档已绑定到当前知识库。");
        }
        return transactions.indexCurrent(target);
    }

    public KnowledgeSyncResult sync(KnowledgeSyncTarget target) {
        KnowledgeSyncOutcome outcome;
        try {
            outcome = transactions.refresh(target);
        } catch (PessimisticLockingFailureException busy) {
            throw new KnowledgeConflictException("文档正在同步，请稍后重试。");
        }
        if (outcome == KnowledgeSyncOutcome.UNCHANGED) {
            return new KnowledgeSyncResult(outcome,
                    library.getDocument(target.userId(), target.knowledgeBaseId(), target.documentId()));
        }
        KnowledgeDocumentDetail doc = transactions.indexCurrent(target);
        return new KnowledgeSyncResult(doc.indexStatus() == KnowledgeIndexStatus.FAILED
                ? KnowledgeSyncOutcome.INDEX_FAILED : outcome, doc);
    }
}
