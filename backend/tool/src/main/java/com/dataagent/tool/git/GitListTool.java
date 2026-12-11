package com.dataagent.tool.git;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** 列出指定分支上目录的直接子项。 */
@Component
public final class GitListTool extends AbstractGiteaTool {
    static final String NAME = "git_list";
    private record GitListArguments(String branch, @ToolParam(required = false) String path,
                         @ToolParam(required = false) Integer offset) { }

    private static final ToolDefinition DEFINITION = definition(NAME,
            "列出指定分支上目录的直接子项。path 省略时从根目录开始，续页时把回执 data.nextOffset 填入 offset，沿用原 branch 和 path。", GitListArguments.class);

    private final GitRepositoryFactory repositoryFactory;

    public GitListTool(GitRepositoryFactory repositoryFactory) {
        super(DEFINITION);
        this.repositoryFactory = repositoryFactory;
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        GitRepository.RepositorySnapshot snapshot = null;
        try {
            GitListArguments input = parse(toolInput, GitListArguments.class);
            snapshot = GitToolContext.from(context).repository(repositoryFactory).snapshot(input.branch());
            return JSON_HELPER.toJson(snapshot.list(input.path(), Objects.requireNonNullElse(input.offset(), 0)));
        } catch (GitRepository.GitRepositoryException failure) {
            throw error(failure, snapshot);
        }
    }
}
