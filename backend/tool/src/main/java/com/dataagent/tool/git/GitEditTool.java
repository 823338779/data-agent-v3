package com.dataagent.tool.git;

import com.dataagent.model.git.GitEditArguments;
import com.dataagent.model.git.GitChangeSetResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;

/** 在当前修改集中新增、替换或删除文件。 */
@Component
public final class GitEditTool extends AbstractGiteaTool<GitEditArguments, GitChangeSetResponse> {
    static final String NAME = "git_edit";

    private static final ToolDefinition DEFINITION = ToolDefinition.builder().name(NAME)
            .description("编辑当前修改集的 UTF-8 普通文件。operation 为 create、replace 或 delete。create 提供 newText；replace 提供唯一匹配的 oldText 与 newText；delete 只需 path。不会提交远端。")
            .inputSchema(JsonSchemaGenerator.generateForType(GitEditArguments.class)).build();
    private final GitRepositoryFactory repositoryFactory;
    private final GitChangeSetService changeSetService;

    public GitEditTool(GitChangeSetService changeSetService, GitRepositoryFactory repositoryFactory) {
        super(DEFINITION);
        this.repositoryFactory = repositoryFactory;
        this.changeSetService = changeSetService;
    }

    @Override
    protected GitEditArguments parse(String input) {
        return GitArgumentReader.read(input, GitEditArguments.class, NAME);
    }

    @Override
    public GitChangeSetResponse execute(GitEditArguments input, ToolContext context) {
        GitToolContext gitToolContext = GitToolContext.from(context);
        return changeSetService.edit(gitToolContext.sessionId(),
                gitToolContext.repository(repositoryFactory), input.path(), input.operation(), input.oldText(), input.newText());
    }
}
