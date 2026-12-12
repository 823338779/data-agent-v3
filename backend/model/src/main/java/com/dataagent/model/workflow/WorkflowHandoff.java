package com.dataagent.model.workflow;

import com.dataagent.model.tool.WorkflowHandoffResult;
import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 启动工作流时与实例绑定一起提交的调用和回执，其中包含未执行的批次尾部。 */
public record WorkflowHandoff(WorkflowHandoffResult request, int assistantMessageSequence,
        List<ToolCall> calls, List<ToolResultPart> receipts) {}
