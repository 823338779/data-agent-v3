package com.dataagent.tool.git;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

/** 开始或恢复会话的代码修改集。 */
@Component
public final class GitBeginEditTool extends GiteaTool {
    static final String NAME = "git_begin_edit";
    private record Input(String branch) { }

    private static final ToolDefinition DEFINITION = definition(NAME,
            "开始或恢复当前会话的代码修改集，绑定当前账号仓库和已有 branch；所有编辑先保存草稿。", Input.class);
    private final GitRepositoryFactory repositories;
    private final GitChangeSetService service;

    public GitBeginEditTool(GitChangeSetService service, GitRepositoryFactory repositories) {
        super(DEFINITION);
        this.repositories = repositories;
        this.service = service;
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        try {
            Input input = parse(toolInput, Input.class);
            GitToolContext turn = GitToolContext.from(context);
            return JSON.toJson(service.begin(turn.sessionId(), turn.repository(repositories), input.branch()));
        } catch (GitRepository.Failure failure) {
            throw error(failure, null);
        }
    }
}
