package com.metricplatform.runtimeimpl.persistence;

import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.ai.chat.messages.Message;

/** 受理新提问后的执行上下文，供 Agent 组装本次模型输入。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RunStartContext {
    /** 本次新登记的运行 ID，后续写入均关联此 ID。 */
    private String runId;
    /** 尚无 checkpoint 时用于回放的原始运行。 */
    private List<ConversationRun> previousRuns;
    /** 最近 checkpoint 的工作消息和已确认的后续消息；无 checkpoint 时为 null。 */
    private List<Message> checkpointMessages;

    public RunStartContext(String runId, List<ConversationRun> previousRuns) {
        this(runId, previousRuns, null);
    }
}
