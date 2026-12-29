package com.dataagent.tool.git;

import com.dataagent.model.git.GitDiscardArguments;
import com.dataagent.model.git.GitDiscardResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.stereotype.Component;

/** 撤销指定文件的修改或放弃整份草稿。 */
@Component
public final class GitDiscardTool extends AbstractGiteaTool<GitDiscardArguments, GitDiscardResponse> {
    static final String NAME = "git_discard";

    public GitDiscardTool(GitChangeSetService git) {
        super(git, GitDiscardArguments.class, NAME,
                "仅在用户要求撤销时使用。撤销当前草稿中 path 文件的修改；省略 path 放弃整份草稿。不会修改远端，提交结果不明时不可丢弃。");
    }

    @Override
    public GitDiscardResponse execute(GitDiscardArguments input, ToolContext context) {
        return git.discard(GitToolContext.from(context), input.path());
    }
}
