package com.dataagent.model.knowledge;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;

/** Elasticsearch 中存储的单个知识分块文档结构。 */
@Getter
@Setter
public class ElasticsearchChunkDocument {

    @JsonProperty("user_id")
    private String userId;

    @JsonProperty("knowledge_base_id")
    private String knowledgeBaseId;

    @JsonProperty("knowledge_base_name")
    private String knowledgeBaseName;

    @JsonProperty("document_id")
    private String documentId;

    @JsonProperty("document_title")
    private String documentTitle;

    @JsonProperty("heading_path")
    private String headingPath;

    @JsonProperty("chunk_index")
    private int chunkIndex;

    @JsonProperty("content")
    private String content;

    @JsonProperty("content_hash")
    private String contentHash;

    @JsonProperty("embedding")
    private List<Float> embedding;

    @JsonProperty("embedding_prefixed")
    private boolean embeddingPrefixed;

    @JsonProperty("updated_at")
    private String updatedAt;
}
