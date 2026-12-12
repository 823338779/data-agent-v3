package com.dataagent.model.knowledge;

import java.util.List;
import java.util.UUID;

/** 按账号权限域执行混合检索的领域接口。 */
public interface KnowledgeRetriever {

    List<KnowledgeSearchHit> search(UUID userId, String query, UUID knowledgeBaseId, int topK);
}
