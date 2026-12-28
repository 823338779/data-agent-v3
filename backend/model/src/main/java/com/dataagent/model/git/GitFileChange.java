package com.dataagent.model.git;

/**
 * 同一文件多次编辑时，保留基准版本的原文，只更新草稿中的最终内容。
 * originalContent 为 null 表示新增，currentContent 为 null 表示删除，空字符串表示文件存在但内容为空。
 */
public record GitFileChange(String originalBlobSha, String originalContent, String currentContent) {
    public String operation() {
        return originalContent == null ? "create" : currentContent == null ? "delete" : "update";
    }
}
