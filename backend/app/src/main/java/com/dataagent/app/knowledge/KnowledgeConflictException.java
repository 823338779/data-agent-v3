package com.dataagent.app.knowledge;

/** 知识库名称冲突等业务状态冲突异常。 */
public class KnowledgeConflictException extends RuntimeException {
    public KnowledgeConflictException(String message) {
        super(message);
    }
}
