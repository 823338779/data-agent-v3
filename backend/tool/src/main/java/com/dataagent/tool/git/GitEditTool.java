package com.dataagent.tool.git;

import com.dataagent.model.git.GitChangeSetResponse;
import com.dataagent.model.git.GitEditArguments;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.stereotype.Component;

@Component
public final class GitEditTool extends AbstractGiteaTool<GitEditArguments, GitChangeSetResponse> {
    static final String NAME = "git_edit";

    public GitEditTool(GitChangeSetService git) {
        super(git, GitEditArguments.class, NAME,
                "按行批量修改草稿中的 UTF-8 文件，不提交远端。先用 git_read 读取当前行号，每次编辑后续改前重新读取。");
    }

    @Override
    public GitChangeSetResponse execute(GitEditArguments input, ToolContext context) {
        return git.edit(GitToolContext.from(context), input);
    }
}
