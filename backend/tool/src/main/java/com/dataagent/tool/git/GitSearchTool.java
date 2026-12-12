package com.dataagent.tool.git;

import com.dataagent.model.git.GitRepositoryException;
import com.dataagent.model.git.GitSearchArguments;
import com.dataagent.model.git.GitSnapshotResponse;
import com.dataagent.model.git.GitSearchData;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** 在指定分支逐字搜索 query。 */
@Component
public final class GitSearchTool extends AbstractGiteaTool<GitSearchArguments, GitSnapshotResponse<GitSearchData>> {
    static final String NAME = "git_search";

    private static final ToolDefinition DEFINITION = ToolDefinition.builder().name(NAME)
            .description("在指定分支逐字搜索 query。target 默认为 content，按文件名搜索用 path。可用 path 限定目录，续页时把回执 data.nextOffset 填入 offset，沿用原搜索条件。若返回 data.suggestedPath，可用 git_read 核对文件。")
            .inputSchema(JsonSchemaGenerator.generateForType(GitSearchArguments.class)).build();

    private final GitRepositoryFactory repositoryFactory;

    public GitSearchTool(GitRepositoryFactory repositoryFactory) {
        super(DEFINITION);
        this.repositoryFactory = repositoryFactory;
    }

    @Override
    protected GitSearchArguments parse(String input) {
        return GitArgumentReader.read(input, GitSearchArguments.class, NAME);
    }

    @Override
    public GitSnapshotResponse<GitSearchData> execute(GitSearchArguments input, ToolContext context) {
        GitRepositorySnapshot snapshot = GitToolContext.from(context).repository(repositoryFactory).snapshot(input.branch());
        try {
            return snapshot.search(input.query(), input.target(), input.path(),
                    Objects.requireNonNullElse(input.offset(), 0));
        } catch (GitRepositoryException failure) {
            throw error(failure, snapshot);
        }
    }
}
