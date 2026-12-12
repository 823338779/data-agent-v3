package com.dataagent.model.knowledge;

/** RAG 运行期在 AgentState 与 ToolContext 中使用的键名常量。 */
public final class KnowledgeContextKeys {

    public static final String INITIAL_HITS = "rag.initialHits";
    public static final String RETRIEVAL_QUERY = "rag.retrievalQuery";

    private KnowledgeContextKeys() {
    }
}
