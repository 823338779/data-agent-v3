package com.dataagent.model.workflow;

import com.dataagent.model.tool.ToolArgumentPatterns;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record StartWorkflowArguments(
        @ToolParam(description = "要启动的工作流名称，从当前已注册的工作流中选择一项。")
        String workflow,
        @ToolParam(description = "交给工作流的用户原始需求和对话中已确认的上下文，至少包含一个非空白字符。")
        @Schema(pattern = ToolArgumentPatterns.NON_BLANK)
        String request) { }
