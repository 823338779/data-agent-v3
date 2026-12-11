package com.dataagent.tool.git;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** 在指定分支逐字搜索 query。 */
@Component
public final class GitSearchTool extends AbstractGiteaTool {
    static final String NAME = "git_search";
    private record GitSearchArguments(String branch, String query, @ToolParam(required = false) String target,
                         @ToolParam(required = false) String path, @ToolParam(required = false) Integer offset) { }

    private static final ToolDefinition DEFINITION = definition(NAME,
            "在指定分支逐字搜索 query。target 默认为 content，按文件名搜索用 path。可用 path 限定目录，续页时把回执 data.nextOffset 填入 offset，沿用原搜索条件。若返回 data.suggestedPath，可用 git_read 核对文件。", GitSearchArguments.class);

    private final GitRepositoryFactory repositoryFactory;

    public GitSearchTool(GitRepositoryFactory repositoryFactory) {
        super(DEFINITION);
        this.repositoryFactory = repositoryFactory;
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        GitRepository.RepositorySnapshot snapshot = null;
        try {
            GitSearchArguments input = parse(toolInput, GitSearchArguments.class);
            snapshot = GitToolContext.from(context).repository(repositoryFactory).snapshot(input.branch());
            return JSON_HELPER.toJson(snapshot.search(input.query(), input.target(), input.path(),
                    Objects.requireNonNullElse(input.offset(), 0)));
        } catch (GitRepository.GitRepositoryException failure) {
            throw error(failure, snapshot);
        }
    }
}
