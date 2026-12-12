package com.dataagent.model.agent;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

/** 模型回复及拦截后实际交给模型的工具范围。 */
public record ModelCallResult(AssistantMessage reply, ToolCallingChatOptions options) {}
