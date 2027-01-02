package com.dataagent.tool.git;

import com.dataagent.model.git.GitDiscardArguments;
import com.dataagent.model.git.GitDiscardResponse;
import com.dataagent.tool.git.helpers.GitChangeSetService;
import com.dataagent.tool.git.helpers.GitToolContext;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.stereotype.Component;

/** 撤销指定文件的修改或放弃整份草稿。 */
@Component
public final class GitDiscardTool extends AbstractGiteaTool<GitDiscardArguments, GitDiscardResponse> {
    static final String NAME = "git_discard";

    public GitDiscardTool(GitChangeSetService git) {
        super(git, GitDiscardArguments.class, NAME,
                "撤销当前草稿中 path 指定文件的修改；省略 path 时放弃整份草稿。不修改远端，提交状态不明时不可丢弃。");
    }

    @Override
    public GitDiscardResponse execute(GitDiscardArguments input, ToolContext context) {
        return git.discard(GitToolContext.from(context), input.path());
    }
}
