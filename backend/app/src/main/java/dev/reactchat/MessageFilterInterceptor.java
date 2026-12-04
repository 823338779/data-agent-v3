package dev.reactchat;

import com.alibaba.cloud.ai.graph.agent.interceptor.ModelCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelInterceptor;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelResponse;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;

/** 仅裁剪当前模型请求，保留系统消息、摘要、当前问题及边界上的完整工具回执组。 */
final class MessageFilterInterceptor extends ModelInterceptor {
    private final int maxMessages;

    MessageFilterInterceptor(int maxMessages) {
        if (maxMessages <= 0) {
            throw new IllegalArgumentException("chat.context.max-messages 必须为正数");
        }
        this.maxMessages = maxMessages;
    }

    @Override
    public String getName() {
        return "message_filter";
    }

    @Override
    public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
        List<Message> messages = request.getMessages();
        if (messages == null || messages.size() <= maxMessages) {
            return handler.call(request);
        }
        int start = messages.size() - maxMessages;
        int firstHistory = 0;
        while (firstHistory < messages.size() && messages.get(firstHistory) instanceof SystemMessage) {
            firstHistory++;
        }
        // 单独保留当前问题，较早的已完成工具组仍按近期窗口过滤。
        int currentQuestion = -1;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof UserMessage
                    && !SummarizationHook.isSummary(messages.get(i), i == firstHistory)) {
                currentQuestion = i;
                break;
            }
        }
        // 工具回执可能有多条；边界向前移动到发起调用的助手消息。
        while (start > 0 && messages.get(start) instanceof ToolResponseMessage) {
            start--;
        }
        List<Message> filtered = new ArrayList<>();
        for (int i = 0; i < start; i++) {
            Message message = messages.get(i);
            if (message instanceof SystemMessage || i == currentQuestion
                    || SummarizationHook.isSummary(message, i == firstHistory)) {
                filtered.add(message);
            }
        }
        filtered.addAll(messages.subList(start, messages.size()));
        return handler.call(ModelRequest.builder(request).messages(filtered).build());
    }
}
