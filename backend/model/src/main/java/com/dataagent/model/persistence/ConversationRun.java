package com.dataagent.model.persistence;

import com.dataagent.model.plan.ExecutionPlan;
import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.ai.chat.messages.Message;

/** 一次用户提问的持久化记录，包含这次运行的状态及按序写入的消息。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ConversationRun {
    /** 冷启动将遗留运行标记为中断时，写入历史的公开说明。 */
    public static final String RESTART_NOTE = "服务重启，本轮已中断。";

    /** 服务端登记本次提问时生成的运行 ID。 */
    private String runId;
    /** 该运行在数据库中的生命周期状态。 */
    private ConversationRunStatus runStatus;
    /** 可向用户展示的终止原因，正常完成时可为空。 */
    private String statusNote;
    /** 按运行内序号排列的 Spring AI 消息，每个已确认的工具调用对应一条工具回执。 */
    private List<Message> messages;
    private ExecutionPlan plan;

    public ConversationRun(String runId, ConversationRunStatus status, String note, List<Message> messages) {
        this(runId, status, note, messages, null);
    }
}
