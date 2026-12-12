package com.dataagent.tool.git;

import com.dataagent.model.git.GitListArguments;
import com.dataagent.model.git.GitSnapshotResponse;
import com.dataagent.model.git.GitListData;
import com.dataagent.model.git.GitRepositoryException;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** 列出指定分支上目录的直接子项。 */
@Component
public final class GitListTool extends AbstractGiteaTool<GitListArguments, GitSnapshotResponse<GitListData>> {
    static final String NAME = "git_list";

    private static final ToolDefinition DEFINITION = ToolDefinition.builder().name(NAME)
            .description("列出指定分支上目录的直接子项。path 省略时从根目录开始，续页时把回执 data.nextOffset 填入 offset，沿用原 branch 和 path。")
            .inputSchema(JsonSchemaGenerator.generateForType(GitListArguments.class)).build();

    private final GitRepositoryFactory repositoryFactory;

    public GitListTool(GitRepositoryFactory repositoryFactory) {
        super(DEFINITION);
        this.repositoryFactory = repositoryFactory;
    }

    @Override
    protected GitListArguments parse(String input) {
        return GitArgumentReader.read(input, GitListArguments.class, NAME);
    }

    @Override
    public GitSnapshotResponse<GitListData> execute(GitListArguments input, ToolContext context) {
        GitRepositorySnapshot snapshot = GitToolContext.from(context).repository(repositoryFactory).snapshot(input.branch());
        try {
            return snapshot.list(input.path(), Objects.requireNonNullElse(input.offset(), 0));
        } catch (GitRepositoryException failure) {
            throw error(failure, snapshot);
        }
    }
}
