package com.dataagent.tool.git;

import com.dataagent.model.git.GitBranchesArguments;
import com.dataagent.model.git.GitBranchesResponse;
import com.dataagent.model.git.GitRepositoryException;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** 分页列出当前账号绑定仓库的分支。 */
@Component
public final class GitBranchesTool extends AbstractGiteaTool<GitBranchesArguments, GitBranchesResponse> {
    static final String NAME = "git_branches";

    private static final ToolDefinition DEFINITION = ToolDefinition.builder().name(NAME)
            .description("列出当前账号绑定仓库的分支名称。page 默认 1；有 nextPage 时据此续页。")
            .inputSchema(JsonSchemaGenerator.generateForType(GitBranchesArguments.class)).build();

    private final GitRepositoryFactory repositoryFactory;

    public GitBranchesTool(GitRepositoryFactory repositoryFactory) {
        super(DEFINITION);
        this.repositoryFactory = repositoryFactory;
    }

    @Override
    protected GitBranchesResponse executeInput(String input, ToolContext context) {
        // 列分支时先检查会话，保留缺少上下文时的错误优先级。
        try {
            GitToolContext.from(context);
        } catch (GitRepositoryException failure) {
            throw error(failure, null);
        }
        return super.executeInput(input, context);
    }

    @Override
    protected GitBranchesArguments parse(String input) {
        return GitArgumentReader.read(input, GitBranchesArguments.class, NAME);
    }

    @Override
    public GitBranchesResponse execute(GitBranchesArguments input, ToolContext context) {
        GitToolContext gitToolContext = GitToolContext.from(context);
        return gitToolContext.repository(repositoryFactory).branches(Objects.requireNonNullElse(input.page(), 1));
    }
}
