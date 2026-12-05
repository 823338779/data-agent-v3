package com.metricplatform.runtimeimpl.tool.git;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

/** 开始或恢复会话的代码修改集。 */
@Component
public final class GitBeginEditTool extends GiteaTool {
    static final String NAME = "git_begin_edit";
    private record Input(String repository, String branch) { }

    private static final ToolDefinition DEFINITION = definition(NAME,
            "开始或恢复当前会话的代码修改集，绑定 repository 和已有 branch；所有编辑先保存草稿。", Input.class);
    private final GitChangeSetService service;

    public GitBeginEditTool(GitChangeSetService service) {
        super(DEFINITION);
        this.service = service;
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        try {
            Input input = parse(toolInput, Input.class);
            return JSON.toJson(service.begin(session(context), repository(context), input.repository(), input.branch()));
        } catch (GitRepository.Failure failure) {
            throw error(failure, null);
        }
    }
}
