package com.dataagent.tool.git;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** 按相对路径读取指定分支的文本，返回原始行号和原文。 */
@Component
public final class GitReadTool extends AbstractGiteaTool {
    static final String NAME = "git_read";
    private record GitReadArguments(String branch, String path, @ToolParam(required = false) Integer startLine,
                         @ToolParam(required = false) Integer endLine) { }

    private static final ToolDefinition DEFINITION = definition(NAME,
            "按相对路径读取指定分支的文本，返回原始行号和原文。startLine 默认 1，endLine 可省略，两端均包含，续读时把回执 data.nextLine 填入 startLine，沿用原 branch 和 path。", GitReadArguments.class);

    private final GitRepositoryFactory repositoryFactory;

    public GitReadTool(GitRepositoryFactory repositoryFactory) {
        super(DEFINITION);
        this.repositoryFactory = repositoryFactory;
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        GitRepository.RepositorySnapshot snapshot = null;
        try {
            GitReadArguments input = parse(toolInput, GitReadArguments.class);
            snapshot = GitToolContext.from(context).repository(repositoryFactory).snapshot(input.branch());
            return JSON_HELPER.toJson(snapshot.read(input.path(), Objects.requireNonNullElse(input.startLine(), 1), input.endLine()));
        } catch (GitRepository.GitRepositoryException failure) {
            throw error(failure, snapshot);
        }
    }
}
