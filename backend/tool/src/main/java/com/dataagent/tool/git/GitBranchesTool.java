package com.dataagent.tool.git;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** 分页列出当前账号绑定仓库的分支。 */
@Component
public final class GitBranchesTool extends AbstractGiteaTool {
    static final String NAME = "git_branches";
    private record GitBranchesArguments(@ToolParam(required = false) Integer page) { }

    private static final ToolDefinition DEFINITION = definition(NAME,
            "列出当前账号绑定仓库的分支名称。page 默认 1；有 nextPage 时据此续页。", GitBranchesArguments.class);

    private final GitRepositoryFactory repositoryFactory;

    public GitBranchesTool(GitRepositoryFactory repositoryFactory) {
        super(DEFINITION);
        this.repositoryFactory = repositoryFactory;
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        try {
            GitToolContext gitToolContext = GitToolContext.from(context);
            GitBranchesArguments input = parse(toolInput, GitBranchesArguments.class);
            return JSON_HELPER.toJson(gitToolContext.repository(repositoryFactory).branches(Objects.requireNonNullElse(input.page(), 1)));
        } catch (GitRepository.GitRepositoryException failure) {
            throw error(failure, null);
        }
    }
}
