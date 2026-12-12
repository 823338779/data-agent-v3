package com.dataagent.app.config;

import lombok.Getter;
import lombok.Setter;

/** 混合检索与 RRF 融合参数。 */
@Getter
@Setter
public class RagRetrievalProperties {
    private int bm25TopK = 20;
    private double bm25MinScore = 1.0;
    private int vectorTopK = 20;
    private float vectorMinSimilarity = 0.55f;
    private int rrfK = 60;
    private int beforeAgentTopK = 5;
    private int toolDefaultTopK = 5;
}
