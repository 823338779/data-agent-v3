package com.dataagent.tool.git;

import com.dataagent.model.git.GitChangeSetResponse;
import com.dataagent.model.git.GitDeleteArguments;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.stereotype.Component;

@Component
public final class GitDeleteTool extends AbstractGiteaTool<GitDeleteArguments, GitChangeSetResponse> {
    static final String NAME = "git_delete";

    public GitDeleteTool(GitChangeSetService git) {
        super(git, GitDeleteArguments.class, NAME,
                "在会话草稿中删除整个 UTF-8 文件，不提交远端。删除部分行请用 git_edit。");
    }

    @Override
    public GitChangeSetResponse execute(GitDeleteArguments input, ToolContext context) {
        return git.delete(GitToolContext.from(context), input);
    }
}
