package com.dataagent.tool.git;

import com.dataagent.model.git.GitBeginEditArguments;
import com.dataagent.model.git.GitRepositoryException;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

/** 开始或恢复会话的代码修改集。 */
@Component
public final class GitBeginEditTool extends AbstractGiteaTool {
    static final String NAME = "git_begin_edit";

    private static final ToolDefinition DEFINITION = definition(NAME,
            "开始或恢复当前会话的代码修改集，绑定当前账号仓库和已有 branch；所有编辑先保存草稿。若 ACTIVE_CHANGE_SET，先用 git_diff 核对已有草稿，不要继续编辑另一分支的草稿。", GitBeginEditArguments.class);
    private final GitRepositoryFactory repositoryFactory;
    private final GitChangeSetService changeSetService;

    public GitBeginEditTool(GitChangeSetService changeSetService, GitRepositoryFactory repositoryFactory) {
        super(DEFINITION);
        this.repositoryFactory = repositoryFactory;
        this.changeSetService = changeSetService;
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        try {
            GitBeginEditArguments input = parse(toolInput, GitBeginEditArguments.class);
            GitToolContext gitToolContext = GitToolContext.from(context);
            return JSON_HELPER.toJson(changeSetService.begin(gitToolContext.sessionId(), gitToolContext.repository(repositoryFactory), input.branch()));
        } catch (GitRepositoryException failure) {
            throw error(failure, null);
        }
    }
}
