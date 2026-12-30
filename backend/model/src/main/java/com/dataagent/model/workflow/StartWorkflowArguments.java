package com.dataagent.model.workflow;

import com.dataagent.model.tool.ToolArgumentPatterns;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record StartWorkflowArguments(
        @ToolParam(description = "要启动的工作流名称，从当前已注册的工作流中选择一项。")
        String workflow,
        @ToolParam(description = "交给目标工作流独立执行的完整任务指令、需求说明与已确认的必要上下文，至少包含一个非空白字符。")
        @Schema(pattern = ToolArgumentPatterns.NON_BLANK)
        String request) { }
