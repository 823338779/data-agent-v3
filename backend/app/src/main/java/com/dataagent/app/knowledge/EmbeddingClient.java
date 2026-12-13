package com.dataagent.app.knowledge;

import java.util.List;

/** 文本向量化客户端接口。 */
public interface EmbeddingClient {

    default List<float[]> embedDocuments(List<String> documents) {
        return embed(documents);
    }

    default List<float[]> embedQueries(List<String> queries) {
        return embed(queries);
    }

    /** 直接编码已格式化的文本。 */
    List<float[]> embed(List<String> inputs);
}
