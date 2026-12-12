package com.dataagent.app.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** RAG 整体配置属性。 */
@Getter
@Setter
@ConfigurationProperties(prefix = "app.rag")
public class RagProperties {
    private boolean enabled = true;
    private RagElasticsearchProperties elasticsearch = new RagElasticsearchProperties();
    private RagEmbeddingProperties embedding = new RagEmbeddingProperties();
    private RagChunkProperties chunk = new RagChunkProperties();
    private RagRetrievalProperties retrieval = new RagRetrievalProperties();
}
