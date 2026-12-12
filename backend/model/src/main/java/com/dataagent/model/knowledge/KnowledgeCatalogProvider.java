package com.dataagent.model.knowledge;

import java.util.List;
import java.util.UUID;

/** 提供当前账号下可用知识库目录的领域接口。 */
public interface KnowledgeCatalogProvider {

    List<KnowledgeBaseSummary> listCatalog(UUID userId);
}
