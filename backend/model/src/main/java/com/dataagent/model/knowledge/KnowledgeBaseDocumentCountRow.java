package com.dataagent.model.knowledge;

import java.util.UUID;

import lombok.Getter;
import lombok.Setter;

/** 按知识库聚合文档数量的查询结果行。 */
@Getter
@Setter
public class KnowledgeBaseDocumentCountRow {
    private UUID knowledgeBaseId;
    private long docCount;
}
