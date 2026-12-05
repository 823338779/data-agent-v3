package com.metricplatform.runtimeimpl.tool.git;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** 分页列出当前账号绑定仓库的分支。 */
@Component
public final class GitBranchesTool extends GiteaTool {
    static final String NAME = "git_branches";
    private record Input(@ToolParam(required = false) Integer page) { }

    private static final ToolDefinition DEFINITION = definition(NAME,
            "列出当前账号绑定仓库的分支名称。page 默认 1；有 nextPage 时据此续页。", Input.class);

    public GitBranchesTool() {
        super(DEFINITION);
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        try {
            GitRepository repository = repository(context);
            Input input = parse(toolInput, Input.class);
            return JSON.toJson(repository.branches(Objects.requireNonNullElse(input.page(), 1)));
        } catch (GitRepository.Failure failure) {
            throw error(failure, null);
        }
    }
}
