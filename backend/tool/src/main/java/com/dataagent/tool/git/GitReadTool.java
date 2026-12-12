package com.dataagent.tool.git;

import com.dataagent.model.git.GitReadArguments;
import com.dataagent.model.git.GitSnapshotResponse;
import com.dataagent.model.git.GitReadData;
import com.dataagent.model.git.GitRepositoryException;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** 按相对路径读取指定分支的文本，返回原始行号和原文。 */
@Component
public final class GitReadTool extends AbstractGiteaTool<GitReadArguments, GitSnapshotResponse<GitReadData>> {
    static final String NAME = "git_read";

    private static final ToolDefinition DEFINITION = ToolDefinition.builder().name(NAME)
            .description("按相对路径读取指定分支的文本，返回原始行号和原文。startLine 默认 1，endLine 可省略，两端均包含，续读时把回执 data.nextLine 填入 startLine，沿用原 branch 和 path。")
            .inputSchema(JsonSchemaGenerator.generateForType(GitReadArguments.class)).build();

    private final GitRepositoryFactory repositoryFactory;

    public GitReadTool(GitRepositoryFactory repositoryFactory) {
        super(DEFINITION);
        this.repositoryFactory = repositoryFactory;
    }

    @Override
    protected GitReadArguments parse(String input) {
        return GitArgumentReader.read(input, GitReadArguments.class, NAME);
    }

    @Override
    public GitSnapshotResponse<GitReadData> execute(GitReadArguments input, ToolContext context) {
        GitRepositorySnapshot snapshot = GitToolContext.from(context).repository(repositoryFactory).snapshot(input.branch());
        try {
            return snapshot.read(input.path(), Objects.requireNonNullElse(input.startLine(), 1), input.endLine());
        } catch (GitRepositoryException failure) {
            throw error(failure, snapshot);
        }
    }
}
