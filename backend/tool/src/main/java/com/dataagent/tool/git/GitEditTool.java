package com.dataagent.tool.git;

import com.dataagent.model.git.GitChangeSetResponse;
import com.dataagent.model.git.GitEditArguments;
import com.dataagent.tool.git.helpers.GitChangeSetService;
import com.dataagent.tool.git.helpers.GitToolContext;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.stereotype.Component;

@Component
public final class GitEditTool extends AbstractGiteaTool<GitEditArguments, GitChangeSetResponse> {
    static final String NAME = "git_edit";

    public GitEditTool(GitChangeSetService git) {
        super(git, GitEditArguments.class, NAME,
                "按行号范围批量修改会话草稿中的 UTF-8 文件，不提交远端。");
    }

    @Override
    public GitChangeSetResponse execute(GitEditArguments input, ToolContext context) {
        return git.edit(GitToolContext.from(context), input);
    }
}
