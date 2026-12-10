package com.dataagent.runtime.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.CheckpointState.AgentExecutionState;
import com.dataagent.runtime.helper.ConversationTranscript;
import org.springframework.ai.chat.messages.Message;

/** 一次 Agent 运行的可变工作状态，直接向 Hook 和工具拦截器暴露消息、待答断点和业务数据。 */
public final class AgentState {
    private List<Message> messages;
    private PendingToolBatch pendingToolBatch;
    private final Map<String, Object> businessData;

    public AgentState(List<Message> messages) {
        this.messages = new ArrayList<>(messages);
        this.businessData = new LinkedHashMap<>();
    }

    public AgentState(CheckpointState state) {
        // 运行中的修改留在内存副本，不改动此前读取的持久化状态。
        this.messages = new ArrayList<>(ConversationTranscript.copyMessages(state.executionState().messages()));
        this.pendingToolBatch = state.executionState().pendingToolBatch();
        this.businessData = ConversationTranscript.copyValues(state.businessData());
    }

    public List<Message> messages() {
        return List.copyOf(messages);
    }

    public void appendMessage(Message message) {
        messages.add(message);
    }

    public void replaceMessages(List<Message> updated) {
        messages = new ArrayList<>(updated);
    }

    public PendingToolBatch pendingToolBatch() {
        return pendingToolBatch;
    }

    public PendingQuestion pendingQuestion() {
        return pendingToolBatch == null ? null : pendingToolBatch.pendingQuestion();
    }

    public void setPendingToolBatch(PendingToolBatch pending) {
        this.pendingToolBatch = pending;
    }

    public Map<String, Object> businessData() {
        return businessData;
    }

    /** 导出可持久化快照，对消息和业务数据做深拷贝。 */
    public CheckpointState checkpoint() {
        return new CheckpointState(
                new AgentExecutionState(ConversationTranscript.copyMessages(messages), pendingToolBatch),
                ConversationTranscript.copyValues(businessData));
    }
}
