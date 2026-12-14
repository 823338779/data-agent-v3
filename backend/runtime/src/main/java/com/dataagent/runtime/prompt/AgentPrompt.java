package com.dataagent.runtime.prompt;

import java.util.ArrayList;
import java.util.List;

import com.dataagent.runtime.hookImpl.ConversationSummarizerHook;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

/** 只改本次推理的主系统提示词，保留历史摘要和持久化消息。 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class AgentPrompt {
    public static boolean hasTool(Prompt prompt, String name) {
        return prompt.getOptions() instanceof ToolCallingChatOptions options && options.getToolCallbacks() != null
                && options.getToolCallbacks().stream().anyMatch(tool -> name.equals(tool.getToolDefinition().name()));
    }

    public static Prompt appendInstructions(Prompt prompt, String extra) {
        List<Message> messages = new ArrayList<>(prompt.getInstructions());
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i) instanceof SystemMessage system && !ConversationSummarizerHook.isSummary(system)) {
                messages.remove(i);
                messages.add(0, system.mutate().text(system.getText() + "\n\n" + extra).build());
                return new Prompt(messages, prompt.getOptions());
            }
        }
        messages.add(0, new SystemMessage(extra));
        return new Prompt(messages, prompt.getOptions());
    }
}
