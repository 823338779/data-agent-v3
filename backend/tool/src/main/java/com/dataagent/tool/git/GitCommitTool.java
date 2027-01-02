package com.dataagent.tool.git;

import com.dataagent.model.git.GitCommitArguments;
import com.dataagent.model.git.GitChangeSetResponse;
import com.dataagent.tool.git.helpers.GitChangeSetService;
import com.dataagent.tool.git.helpers.GitToolContext;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.stereotype.Component;

/** 提交当前修改集，或确认先前提交的结果。 */
@Component
public final class GitCommitTool extends AbstractGiteaTool<GitCommitArguments, GitChangeSetResponse> {
    static final String NAME = "git_commit";

    public GitCommitTool(GitChangeSetService git) {
        super(git, GitCommitArguments.class, NAME,
                "将当前修改集一次提交到会话绑定的已有分支，message 为提交说明。会写入远端，不执行 dbt 或发布。SUBMITTING 时查询原结果，COMMITTED 时返回已有提交。");
    }

    @Override
    public GitChangeSetResponse execute(GitCommitArguments input, ToolContext context) {
        return git.commit(GitToolContext.from(context), input.message());
    }
}
