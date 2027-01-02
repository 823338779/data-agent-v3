package com.dataagent.tool.git;

import com.dataagent.model.git.GitSearchArguments;
import com.dataagent.model.git.GitSnapshotResponse;
import com.dataagent.model.git.GitSearchData;
import com.dataagent.tool.git.helpers.GitChangeSetService;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** 在指定分支逐字搜索 query。 */
@Component
public final class GitSearchTool extends AbstractGiteaTool<GitSearchArguments, GitSnapshotResponse<GitSearchData>> {
    static final String NAME = "git_search";

    public GitSearchTool(GitChangeSetService git) {
        super(git, GitSearchArguments.class, NAME,
                "在当前会话绑定分支逐字搜索 query。target 默认为 content，按文件名搜索用 path，可用 path 限定目录；续页时将回执 data.nextOffset 填入 offset。");
    }

    @Override
    public GitSnapshotResponse<GitSearchData> execute(GitSearchArguments input, ToolContext context) {
        return withSnapshot(context, snapshot -> snapshot.search(input.query(), input.target(), input.path(),
                Objects.requireNonNullElse(input.offset(), 0)));
    }
}
