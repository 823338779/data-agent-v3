package com.dataagent.tool.git;

import com.dataagent.model.git.GitEditArguments;
import com.dataagent.model.git.GitRepositoryException;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

/** 在当前修改集中新增、替换或删除文件。 */
@Component
public final class GitEditTool extends AbstractGiteaTool {
    static final String NAME = "git_edit";

    private static final ToolDefinition DEFINITION = definition(NAME,
            "编辑当前修改集的 UTF-8 普通文件。operation 为 create、replace 或 delete。create 提供 newText；replace 提供唯一匹配的 oldText 与 newText；delete 只需 path。不会提交远端。", GitEditArguments.class);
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
            GitEditArguments input = parse(toolInput, GitEditArguments.class);
            GitToolContext gitToolContext = GitToolContext.from(context);
            return JSON_HELPER.toJson(changeSetService.edit(gitToolContext.sessionId(), gitToolContext.repository(repositoryFactory), input.path(), input.operation(), input.oldText(), input.newText()));
        } catch (GitRepositoryException failure) {
            throw error(failure, null);
        }
    }
}
