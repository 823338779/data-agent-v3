package com.dataagent.model.account;

import java.util.UUID;

/** 单次运行固定的账号配置；不得序列化到消息、事件或持久状态。 */
public record AccountToolContext(UUID userId, String repositoryName, String giteaToken,
                                 long configVersion, String credentialErrorMessage) {
    public static final String TOOL_CONTEXT_KEY = "account";

    @Override
    public String toString() {
        return "AccountToolContext[userId=" + userId + ", repository=" + repositoryName
                + ", configVersion=" + configVersion + ", token=[REDACTED]]";
    }
}
