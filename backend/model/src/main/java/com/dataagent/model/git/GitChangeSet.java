package com.dataagent.model.git;

import java.util.LinkedHashMap;
import java.util.Map;
import lombok.Data;

/** 一个会话当前的代码修改；原文不变，编辑只更新最终内容。 */
@Data
public class GitChangeSet {
    public enum Status { DRAFT, SUBMITTING, COMMITTED }

    private String changeSetId;
    private String sessionId;
    private String repositoryName;
    private String branchName;
    private String baseCommitSha;
    private Status status = Status.DRAFT;
    private Map<String, FileChange> fileChangesByPath = new LinkedHashMap<>();
    private String commitMessage;
    private String committedCommitSha;
    private String commitUrl;

    /** originalContent 为空表示新增，currentContent 为空表示删除；空字符串表示空文件。 */
    public record FileChange(String originalBlobSha, String originalContent, String currentContent) {
        public String operation() {
            return originalContent == null ? "create" : currentContent == null ? "delete" : "update";
        }
    }
}
