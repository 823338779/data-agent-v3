package com.dataagent.tool.git;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

/** 提交当前修改集，或确认先前提交的结果。 */
@Component
public final class GitCommitTool extends GiteaTool {
    static final String NAME = "git_commit";
    private record Input(String message) { }

    private static final ToolDefinition DEFINITION = definition(NAME,
            "将当前修改集一次提交到绑定的已有分支，message 为提交说明。仅在用户要求提交时使用；SUBMITTING 时重复调用只查询结果，COMMITTED 时返回已有提交。", Input.class);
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
            Input input = parse(toolInput, Input.class);
            GitToolContext turn = GitToolContext.from(context);
            return JSON.toJson(changeSetService.commit(turn.sessionId(), turn.repository(repositoryFactory), input.message()));
        } catch (GitRepository.GitRepositoryException failure) {
            throw error(failure, null);
        }
    }
}
