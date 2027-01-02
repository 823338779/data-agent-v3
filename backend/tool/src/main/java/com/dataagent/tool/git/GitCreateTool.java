package com.dataagent.tool.git;

import com.dataagent.model.git.GitChangeSetResponse;
import com.dataagent.model.git.GitCreateArguments;
import com.dataagent.tool.git.helpers.GitChangeSetService;
import com.dataagent.tool.git.helpers.GitToolContext;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.stereotype.Component;

@Component
public final class GitCreateTool extends AbstractGiteaTool<GitCreateArguments, GitChangeSetResponse> {
    static final String NAME = "git_create";

    public GitCreateTool(GitChangeSetService git) {
        super(git, GitCreateArguments.class, NAME,
                "在会话草稿中新建 UTF-8 文件，不覆盖已有文件，不提交远端。");
    }

    @Override
    public GitChangeSetResponse execute(GitCreateArguments input, ToolContext context) {
        return git.create(GitToolContext.from(context), input);
    }
}
