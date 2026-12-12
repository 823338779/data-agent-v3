package com.dataagent.app.knowledge;

/** 知识库或文档不存在（含非当前账号资源）。 */
public class KnowledgeNotFoundException extends RuntimeException {
    public KnowledgeNotFoundException(String message) {
        super(message);
    }
}
