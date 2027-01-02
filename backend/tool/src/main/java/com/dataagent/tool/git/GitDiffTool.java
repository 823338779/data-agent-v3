package com.dataagent.tool.git;

import com.dataagent.model.git.GitDiffArguments;
import com.dataagent.model.git.GitDiffResponse;
import com.dataagent.tool.git.helpers.GitChangeSetService;
import com.dataagent.tool.git.helpers.GitToolContext;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.stereotype.Component;

/** 查看当前修改集的文件清单与差异。 */
@Component
public final class GitDiffTool extends AbstractGiteaTool<GitDiffArguments, GitDiffResponse> {
    static final String NAME = "git_diff";

    public GitDiffTool(GitChangeSetService git) {
        super(git, GitDiffArguments.class, NAME,
                "查看当前修改集状态、文件清单和 unified diff，可用 path 限定文件。truncated 表示 diff 超出显示上限。");
    }

    @Override
    public GitDiffResponse execute(GitDiffArguments input, ToolContext context) {
        return git.diff(GitToolContext.from(context), input.path());
    }
}
