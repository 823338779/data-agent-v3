package com.dataagent.app.config;

import lombok.Getter;
import lombok.Setter;

/** Markdown 切分参数。 */
@Getter
@Setter
public class RagChunkProperties {
    private int maxChars = 800;
    private int overlapChars = 150;
}
