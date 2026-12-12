package com.dataagent.tool.git;

import com.dataagent.model.git.GitCommitArguments;
import com.dataagent.model.git.GitChangeSetResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;

/** 提交当前修改集，或确认先前提交的结果。 */
@Component
public final class GitCommitTool extends AbstractGiteaTool<GitCommitArguments, GitChangeSetResponse> {
    static final String NAME = "git_commit";

    private static final ToolDefinition DEFINITION = ToolDefinition.builder().name(NAME)
            .description("将当前修改集一次提交到绑定的已有分支，message 为提交说明。会写远端，不会运行 dbt 或发布。普通对话仅在用户明确要求提交当前草稿时调用；dbt-modeling 由审阅确认后的节点提交。SUBMITTING 时只查询原结果，COMMITTED 时返回已有提交。")
            .inputSchema(JsonSchemaGenerator.generateForType(GitCommitArguments.class)).build();
    private final GitRepositoryFactory repositoryFactory;
    private final GitChangeSetService changeSetService;

    public GitCommitTool(GitChangeSetService changeSetService, GitRepositoryFactory repositoryFactory) {
        super(DEFINITION);
        this.repositoryFactory = repositoryFactory;
        this.changeSetService = changeSetService;
    }

    @Override
    protected GitCommitArguments parse(String input) {
        return GitArgumentReader.read(input, GitCommitArguments.class, NAME);
    }

    @Override
    public GitChangeSetResponse execute(GitCommitArguments input, ToolContext context) {
        GitToolContext gitToolContext = GitToolContext.from(context);
        return changeSetService.commit(gitToolContext.sessionId(),
                gitToolContext.repository(repositoryFactory), input.message());
    }
}
