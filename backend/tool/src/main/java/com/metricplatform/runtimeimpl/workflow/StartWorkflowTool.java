package com.metricplatform.runtimeimpl.workflow;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/** 向模型声明启动动作；工作流由 runtime 在确认后启动。 */
public final class StartWorkflowTool implements ToolCallback {
    public static final String NAME = "start_workflow";
    private final ToolDefinition definition = ToolDefinition.builder().name(NAME)
            .description("仅当用户在刚才的启动确认中明确同意时启动工作流。拒绝时继续聊天，反问时解释并再次征求同意。")
            .inputSchema("{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}").build();
    public ToolDefinition getToolDefinition() { return definition; }
    public String call(String arguments) { throw new IllegalStateException("启动需要已回复的工作流确认"); }
}
