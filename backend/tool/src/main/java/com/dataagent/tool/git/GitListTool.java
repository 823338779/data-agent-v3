package com.dataagent.tool.git;

import com.dataagent.model.git.GitListArguments;
import com.dataagent.model.git.GitSnapshotResponse;
import com.dataagent.model.git.GitListData;
import com.dataagent.tool.git.helpers.GitChangeSetService;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** 列出指定分支上目录的直接子项。 */
@Component
public final class GitListTool extends AbstractGiteaTool<GitListArguments, GitSnapshotResponse<GitListData>> {
    static final String NAME = "git_list";

    public GitListTool(GitChangeSetService git) {
        super(git, GitListArguments.class, NAME,
                "列出当前会话绑定分支上目录的直接子项。path 省略时从根目录开始，续页时把回执 data.nextOffset 填入 offset，沿用原 path。");
    }

    @Override
    public GitSnapshotResponse<GitListData> execute(GitListArguments input, ToolContext context) {
        return withSnapshot(context, snapshot -> snapshot.list(input.path(), Objects.requireNonNullElse(input.offset(), 0)));
    }
}
