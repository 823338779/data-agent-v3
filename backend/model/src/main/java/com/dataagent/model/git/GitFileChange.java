package com.dataagent.model.git;

/** originalContent 为空表示新增，currentContent 为空表示删除；空字符串表示空文件。 */
public record GitFileChange(String originalBlobSha, String originalContent, String currentContent) {
    public String operation() {
        return originalContent == null ? "create" : currentContent == null ? "delete" : "update";
    }
}
