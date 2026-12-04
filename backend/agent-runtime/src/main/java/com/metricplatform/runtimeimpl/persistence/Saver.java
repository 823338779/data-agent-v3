package com.metricplatform.runtimeimpl.persistence;

import java.util.List;
import java.util.Optional;

import com.metricplatform.runtimeimpl.persistence.ConversationStore.Entry;
import com.metricplatform.runtimeimpl.persistence.ConversationStore.Snapshot;
import com.metricplatform.runtimeimpl.persistence.ConversationStore.Start;
import com.metricplatform.runtimeimpl.persistence.ConversationStore.Status;
import com.metricplatform.runtimeimpl.persistence.ConversationStore.Summary;

/** 按 threadId 保存会话与执行进度。一个实例可由多个 Agent 并发复用。 */
public interface Saver {
    /** 原子登记本轮提问，返回此前的历史；同一会话已有活动 Run 时抛出 ConversationStore.Conflict。 */
    Start begin(String threadId, String question);

    /** 向活动 Run 追加已确认的消息或工具回执。 */
    void append(String runId, Entry entry);

    /** 原子提交终态及可选的最后一条消息。 */
    void finish(String runId, Status status, String note, Entry finalEntry);

    /** 按最近活动时间倒序返回至多 50 个会话，时间相同时按 threadId 升序。 */
    List<Summary> recent();

    /** 返回指定会话的一致快照。 */
    Optional<Snapshot> snapshot(String threadId);

    /** 删除会话；活动 Run 与 begin 使用相同的冲突语义。 */
    void clear(String threadId);

    /** 单实例服务冷启动时将遗留的活动 Run 标记为中断。 */
    void interruptActive();
}
