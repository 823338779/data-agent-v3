package com.metricplatform.runtimeimpl.tool.git;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

/** 撤销指定文件的修改或放弃整份草稿。 */
@Component
public final class GitDiscardTool extends GiteaTool {
    static final String NAME = "git_discard";
    private record Input(@ToolParam(required = false) String path) { }

    private static final ToolDefinition DEFINITION = definition(NAME,
            "撤销当前草稿中 path 文件的修改；省略 path 放弃整份草稿。不会修改远端，提交结果不明时不可丢弃。", Input.class);
    private final GitChangeSetService service;

    public GitDiscardTool(GitChangeSetService service) {
        super(DEFINITION);
        this.service = service;
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        try {
            Input input = parse(toolInput, Input.class);
            return JSON.toJson(service.discard(session(context), repository(context), input.path()));
        } catch (GitRepository.Failure failure) {
            throw error(failure, null);
        }
    }
}
