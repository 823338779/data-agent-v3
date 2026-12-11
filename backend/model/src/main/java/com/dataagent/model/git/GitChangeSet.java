package com.dataagent.model.git;

import java.util.LinkedHashMap;
import java.util.Map;
import lombok.Data;

/** 一个会话当前的代码修改；原文不变，编辑只更新最终内容。 */
@Data
public class GitChangeSet {
    private String changeSetId;
    private String sessionId;
    private String repositoryName;
    private String branchName;
    private String baseCommitSha;
    private GitChangeSetStatus status = GitChangeSetStatus.DRAFT;
    private Map<String, GitFileChange> fileChangesByPath = new LinkedHashMap<>();
    private String commitMessage;
    private String committedCommitSha;
    private String commitUrl;
}
