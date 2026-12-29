package com.dataagent.model.persistence;

import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 一次用户提问的持久化记录，包含这次运行的状态及按序写入的事件。 */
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
    /** 按历史事件写入顺序排列，保留工作流节点与工具调用的先后关系。 */
    private List<ConversationHistoryEvent> events;
}
