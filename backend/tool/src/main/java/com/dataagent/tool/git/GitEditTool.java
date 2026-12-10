package com.dataagent.tool.git;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

/** 在当前修改集中新增、替换或删除文件。 */
@Component
public final class GitEditTool extends GiteaTool {
    static final String NAME = "git_edit";
    private record Input(String path, String operation, @ToolParam(required = false) String oldText,
                         @ToolParam(required = false) String newText) { }

    private static final ToolDefinition DEFINITION = definition(NAME,
            "编辑当前修改集的 UTF-8 普通文件。operation 为 create、replace 或 delete。create 提供 newText；replace 提供唯一匹配的 oldText 与 newText；delete 只需 path。不会提交远端。", Input.class);
    private final GitRepositoryFactory repositoryFactory;
    private final GitChangeSetService changeSetService;

    public GitEditTool(GitChangeSetService changeSetService, GitRepositoryFactory repositoryFactory) {
        super(DEFINITION);
        this.repositoryFactory = repositoryFactory;
        this.changeSetService = changeSetService;
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        try {
            Input input = parse(toolInput, Input.class);
            GitToolContext turn = GitToolContext.from(context);
            return JSON.toJson(changeSetService.edit(turn.sessionId(), turn.repository(repositoryFactory), input.path(), input.operation(), input.oldText(), input.newText()));
        } catch (GitRepository.GitRepositoryException failure) {
            throw error(failure, null);
        }
    }
}
