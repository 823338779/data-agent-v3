package com.metricplatform.runtimeimpl.persistence;

import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 受理新提问后的执行上下文，供 Agent 组装本次模型输入。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RunStartContext {
    /** 本次新登记的运行 ID，后续写入均关联此 ID。 */
    private String runId;
    /** 本次提问之前已保存的运行，按会话内的运行顺序排列。 */
    private List<ConversationRun> previousRuns;
}
