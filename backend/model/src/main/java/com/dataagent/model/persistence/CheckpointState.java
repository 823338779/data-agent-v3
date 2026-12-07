package com.dataagent.model.persistence;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.messages.Message;
import com.dataagent.model.workflow.PendingQuestion;

/** 可恢复的 Agent 状态。运行时从 system 恢复执行，不解释 businessData 的键。 */
public record CheckpointState(SystemState system, Map<String, Object> businessData) {
    public CheckpointState {
        businessData = Collections.unmodifiableMap(new LinkedHashMap<>(businessData));
    }

    public static CheckpointState empty() {
        return new CheckpointState(new SystemState(List.of(), Map.of()), Map.of());
    }

    /** workflow 由工作流引擎编码和解释，包含待回复问题及子 Agent 恢复点。 */
    /** 主聊天保存最初的任务和接收时间；启动邀请另存本次提问对应的工作流。 */
    public record ChatOrigin(String question, String askedAt, String invitedWorkflow) {}

    public record SystemState(List<Message> messages, Map<String, Object> workflow, PendingQuestion chatPending, ChatOrigin chatOrigin) {
        public SystemState(List<Message> messages, Map<String, Object> workflow) {
            this(messages, workflow, null, null);
        }
        public SystemState(List<Message> messages, Map<String, Object> workflow, PendingQuestion chatPending) {
            this(messages, workflow, chatPending, null);
        }

        public PendingQuestion pendingQuestion() {
            return chatPending != null ? chatPending : PendingQuestion.fromWorkflow(workflow);
        }

        public SystemState {
            // 旧检查点只在 chatOrigin 中记录邀请，恢复时也展示当前的两个选项。
            if (chatOrigin != null && chatOrigin.invitedWorkflow() != null && chatPending != null && !chatPending.workflowInvitation()) {
                chatPending = new PendingQuestion(chatPending.interruptionId(), chatPending.toolCallId(),
                        chatPending.question(), chatPending.options(), true);
            }
            messages = List.copyOf(messages);
            workflow = Collections.unmodifiableMap(new LinkedHashMap<>(workflow));
        }
    }
}
