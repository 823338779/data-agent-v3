package com.dataagent.model.sandbox;

import java.time.Instant;

/** 会话工作区文件快照，用于识别单次执行新增或修改的文件。 */
public record WorkspaceFileSnapshot(long sizeBytes, String eTag, Instant lastModified) {
}
