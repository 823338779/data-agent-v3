package com.dataagent.app.knowledge;

import java.util.List;

/** 文本向量化客户端接口。 */
public interface EmbeddingClient {

    List<float[]> embed(List<String> inputs);
}
