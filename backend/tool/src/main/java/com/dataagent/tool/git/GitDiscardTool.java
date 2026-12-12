package com.dataagent.tool.git;

import com.dataagent.model.git.GitDiscardArguments;
import com.dataagent.model.git.GitDiscardResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;

/** 撤销指定文件的修改或放弃整份草稿。 */
@Component
public final class GitDiscardTool extends AbstractGiteaTool<GitDiscardArguments, GitDiscardResponse> {
    static final String NAME = "git_discard";

    private static final ToolDefinition DEFINITION = ToolDefinition.builder().name(NAME)
            .description("仅在用户要求撤销时使用。撤销当前草稿中 path 文件的修改；省略 path 放弃整份草稿。不会修改远端，提交结果不明时不可丢弃。")
            .inputSchema(JsonSchemaGenerator.generateForType(GitDiscardArguments.class)).build();
    private final GitChangeSetService changeSetService;

    public GitDiscardTool(GitChangeSetService changeSetService) {
        super(DEFINITION);
        this.changeSetService = changeSetService;
    }

    @Override
    protected GitDiscardArguments parse(String input) {
        return GitArgumentReader.read(input, GitDiscardArguments.class, NAME);
    }

    @Override
    public GitDiscardResponse execute(GitDiscardArguments input, ToolContext context) {
        GitToolContext gitToolContext = GitToolContext.from(context);
        return changeSetService.discard(gitToolContext, input.path());
    }
}
