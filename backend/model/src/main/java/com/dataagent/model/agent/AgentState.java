package com.dataagent.model.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import lombok.Data;
import org.springframework.ai.chat.messages.Message;

/** 一次 Agent 运行的可变工作状态，直接向 Hook 和工具拦截器暴露消息、待答断点和业务数据。 */
@Data
public final class AgentState {
    /** 当前会话的工作消息列表，按时间顺序保存系统、用户、助手和工具消息。 */
    private List<Message> messages;
    /** 当前尚未完成的工具批次断点；为 null 表示不在等待用户回答澄清问题。 */
    private PendingToolBatch pendingToolBatch;
    /** 跨步骤/跨节点传递的业务扩展数据，随快照一起持久化。 */
    private final Map<String, Object> businessData;

    /** 基于初始消息列表创建一份新的可变工作状态（用于全新运行或工作流节点帧）。 */
    public AgentState(List<Message> messages) {
        // 复制为可变列表，避免修改外部传入的原始集合。
        this.messages = new ArrayList<>(messages);
        // 使用 LinkedHashMap 保持业务字段的插入顺序，便于序列化与调试。
        this.businessData = new LinkedHashMap<>();
    }

    /** 返回当前工作消息的不可变快照副本，防止调用方绕过状态方法直接篡改列表。 */
    public List<Message> messages() {
        return List.copyOf(messages);
    }

    /** 向工作消息末尾追加一条新消息。 */
    public void appendMessage(Message message) {
        messages.add(message);
    }

    /** 用新消息列表整体替换当前工作消息（例如摘要压缩或插入工具回执后）。 */
    public void replaceMessages(List<Message> updated) {
        // 转为独立的可变列表，避免外部继续持有并修改内部引用。
        messages = new ArrayList<>(updated);
    }

    /** 返回当前等待用户回答的问题；若未处于暂停待答状态则返回 null。 */
    public PendingQuestion pendingQuestion() {
        return pendingToolBatch == null ? null : pendingToolBatch.pendingQuestion();
    }
}
