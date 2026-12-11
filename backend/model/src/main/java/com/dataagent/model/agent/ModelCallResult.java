package com.dataagent.model.agent;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

/** 单次模型推理的聚合输出及最终生效的工具选项。 */
public record ModelCallResult(AssistantMessage reply, ToolCallingChatOptions effectiveOptions) {}
