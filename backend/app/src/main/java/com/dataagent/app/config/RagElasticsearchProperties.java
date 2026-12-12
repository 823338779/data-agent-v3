package com.dataagent.app.config;

import lombok.Getter;
import lombok.Setter;

/** Elasticsearch 连接与索引配置。 */
@Getter
@Setter
public class RagElasticsearchProperties {
    private String url = "http://127.0.0.1:9200";
    private String indexName = "agent_knowledge_chunks";
    private String analyzer = "cjk";
}
