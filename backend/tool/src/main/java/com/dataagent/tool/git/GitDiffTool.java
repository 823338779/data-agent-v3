package com.dataagent.tool.git;

import com.dataagent.model.git.GitDiffArguments;
import com.dataagent.model.git.GitRepositoryException;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

/** 查看当前修改集的文件清单与差异。 */
@Component
public final class GitDiffTool extends AbstractGiteaTool {
    static final String NAME = "git_diff";

    private static final ToolDefinition DEFINITION = definition(NAME,
            "查看当前修改集状态、文件清单和 unified diff，可用 path 限定文件。truncated 表示 diff 超出显示上限，可结合 git_read 核对。", GitDiffArguments.class);
    private final GitChangeSetService changeSetService;

    public GitDiffTool(GitChangeSetService changeSetService) {
        super(DEFINITION);
        this.changeSetService = changeSetService;
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        try {
            GitDiffArguments input = parse(toolInput, GitDiffArguments.class);
            GitToolContext gitToolContext = GitToolContext.from(context);
            return JSON_HELPER.toJson(changeSetService.diff(gitToolContext.sessionId(), gitToolContext.userId(), input.path()));
        } catch (GitRepositoryException failure) {
            throw error(failure, null);
        }
    }
}
