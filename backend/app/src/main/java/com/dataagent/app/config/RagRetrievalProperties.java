package com.dataagent.app.config;

import lombok.Getter;
import lombok.Setter;

/** 关键词、向量候选范围和预览条数。 */
@Getter
@Setter
public class RagRetrievalProperties {
    private int bm25TopK = 20;
    private double bm25MinScore = 1.0;
    private int vectorTopK = 20;
    private float vectorMinSimilarity = 0.20f;
    private int previewTopK = 5;
}
