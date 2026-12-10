package com.dataagent.tool.git;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

/** 撤销指定文件的修改或放弃整份草稿。 */
@Component
public final class GitDiscardTool extends AbstractGiteaTool {
    static final String NAME = "git_discard";
    private record GitDiscardArguments(@ToolParam(required = false) String path) { }

    private static final ToolDefinition DEFINITION = definition(NAME,
            "仅在用户要求撤销时使用。撤销当前草稿中 path 文件的修改；省略 path 放弃整份草稿。不会修改远端，提交结果不明时不可丢弃。", GitDiscardArguments.class);
    private final GitChangeSetService changeSetService;

    public GitDiscardTool(GitChangeSetService changeSetService) {
        super(DEFINITION);
        this.changeSetService = changeSetService;
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        try {
            GitDiscardArguments input = parse(toolInput, GitDiscardArguments.class);
            GitToolContext gitToolContext = GitToolContext.from(context);
            return JSON_HELPER.toJson(changeSetService.discard(gitToolContext, input.path()));
        } catch (GitRepository.GitRepositoryException failure) {
            throw error(failure, null);
        }
    }
}
