package com.dataagent.tool.git;

import com.dataagent.model.git.GitReadArguments;
import com.dataagent.model.git.GitSnapshotResponse;
import com.dataagent.model.git.GitReadData;
import com.dataagent.tool.git.helpers.GitChangeSetService;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** 按相对路径读取指定分支的文本，返回原始行号和原文。 */
@Component
public final class GitReadTool extends AbstractGiteaTool<GitReadArguments, GitSnapshotResponse<GitReadData>> {
    static final String NAME = "git_read";

    public GitReadTool(GitChangeSetService git) {
        super(git, GitReadArguments.class, NAME,
                "按相对路径读取当前会话绑定分支的文本，返回原始行号和原文。startLine 默认 1，endLine 可省略，两端均包含，续读时把回执 data.nextLine 填入 startLine，沿用原 path。");
    }

    @Override
    public GitSnapshotResponse<GitReadData> execute(GitReadArguments input, ToolContext context) {
        return withSnapshot(context, snapshot -> snapshot.read(input.path(),
                Objects.requireNonNullElse(input.startLine(), 1), input.endLine()));
    }
}
