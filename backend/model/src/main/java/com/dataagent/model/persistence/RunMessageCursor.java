package com.dataagent.model.persistence;

import com.dataagent.model.account.AccountIdentity;

/** 定位一次活跃 Run 内当前落库消息的归属账号、运行 ID、消息序号与模型调用轮次。 */
public record RunMessageCursor(
        AccountIdentity identity,
        String runId,
        int messageSequence,
        int modelIteration) {
}
