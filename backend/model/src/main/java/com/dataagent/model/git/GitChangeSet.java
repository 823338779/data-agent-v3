package com.dataagent.model.git;

import java.util.LinkedHashMap;
import java.util.Map;
import lombok.Data;

/**
 * 一个会话同时只能有一个活跃的变更集，代表准备合并为一次 Git 提交的所有文件修改。
 * 编辑期间修改保存在数据库中，调用 git_commit 时才将这些修改一次性写入远端分支。
 * 提交成功后保留提交结果，供重复调用时查询，直到开始下一次编辑。
 */
@Data
public class GitChangeSet {
    /** 创建草稿时生成，随提交说明写入远端，用于在提交结果未知时查找对应的提交。 */
    private String changeSetId;
    private String sessionId;
    private String repositoryName;
    private String branchName;
    /** 开始编辑时分支指向的提交，作为整个变更集的比较基准。 */
    private String baseCommitSha;
    private GitChangeSetStatus status = GitChangeSetStatus.DRAFT;
    /** 按编辑顺序保存每个路径相对基准版本的最终差异，改回原文后移除该路径。 */
    private Map<String, GitFileChange> fileChangesByPath = new LinkedHashMap<>();
    private String commitMessage;
    /** 远端确认提交成功后返回的 Git 提交 SHA。 */
    private String committedCommitSha;
    private String commitUrl;
}
