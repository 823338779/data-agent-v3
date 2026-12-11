package com.dataagent.tool.git;

import com.dataagent.model.git.GitCommitArguments;
import com.dataagent.model.git.GitRepositoryException;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

/** 提交当前修改集，或确认先前提交的结果。 */
@Component
public final class GitCommitTool extends AbstractGiteaTool {
    static final String NAME = "git_commit";

    private static final ToolDefinition DEFINITION = definition(NAME,
            "将当前修改集一次提交到绑定的已有分支，message 为提交说明。会写远端，不会运行 dbt 或发布。普通对话仅在用户明确要求提交当前草稿时调用；dbt-modeling 由审阅确认后的节点提交。SUBMITTING 时只查询原结果，COMMITTED 时返回已有提交。", GitCommitArguments.class);
    private final GitRepositoryFactory repositoryFactory;
    private final GitChangeSetService changeSetService;

    public GitCommitTool(GitChangeSetService changeSetService, GitRepositoryFactory repositoryFactory) {
        super(DEFINITION);
        this.repositoryFactory = repositoryFactory;
        this.changeSetService = changeSetService;
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        try {
            GitCommitArguments input = parse(toolInput, GitCommitArguments.class);
            GitToolContext gitToolContext = GitToolContext.from(context);
            return JSON_HELPER.toJson(changeSetService.commit(gitToolContext.sessionId(), gitToolContext.repository(repositoryFactory), input.message()));
        } catch (GitRepositoryException failure) {
            throw error(failure, null);
        }
    }
}
