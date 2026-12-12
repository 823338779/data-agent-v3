package com.dataagent.tool.git;

import com.dataagent.model.git.GitDiffArguments;
import com.dataagent.model.git.GitDiffResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;

/** 查看当前修改集的文件清单与差异。 */
@Component
public final class GitDiffTool extends AbstractGiteaTool<GitDiffArguments, GitDiffResponse> {
    static final String NAME = "git_diff";

    private static final ToolDefinition DEFINITION = ToolDefinition.builder().name(NAME)
            .description("查看当前修改集状态、文件清单和 unified diff，可用 path 限定文件。truncated 表示 diff 超出显示上限，可结合 git_read 核对。")
            .inputSchema(JsonSchemaGenerator.generateForType(GitDiffArguments.class)).build();
    private final GitChangeSetService changeSetService;

    public GitDiffTool(GitChangeSetService changeSetService) {
        super(DEFINITION);
        this.changeSetService = changeSetService;
    }

    @Override
    protected GitDiffArguments parse(String input) {
        return GitArgumentReader.read(input, GitDiffArguments.class, NAME);
    }

    @Override
    public GitDiffResponse execute(GitDiffArguments input, ToolContext context) {
        GitToolContext gitToolContext = GitToolContext.from(context);
        return changeSetService.diff(gitToolContext.sessionId(), gitToolContext.userId(), input.path());
    }
}
