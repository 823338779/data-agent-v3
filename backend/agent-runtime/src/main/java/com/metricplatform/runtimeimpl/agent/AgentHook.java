package com.metricplatform.runtimeimpl.agent;

import java.util.List;

import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.prompt.Prompt;

/** 每轮推理前，按当前模型请求的消息和工具配置检查上下文窗口。 */
@FunctionalInterface
public interface AgentHook {

    /**
     * 将 prompt 作为只读输入，返回完整消息列表，供下一个 Hook 或本轮模型使用。无需调整时可直接返回 {@code prompt.getInstructions()}。
     * 压缩时保留系统指令、当前问题以及仍需回传的工具调用和配对回执。
     * 后续工具轮次在返回的消息上继续，会话存储仍记录原始交互。
     */
    List<Message> beforeModel(Prompt prompt);
}
