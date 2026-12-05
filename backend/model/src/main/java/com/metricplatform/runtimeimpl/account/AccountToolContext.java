package com.metricplatform.runtimeimpl.account;

import java.util.UUID;

/** 单次运行固定的账号配置；不得序列化到消息、事件或持久状态。 */
public record AccountToolContext(UUID userId, String repository, String token,
                                 long configVersion, String credentialError) {
    public static final String KEY = "account";

    @Override
    public String toString() {
        return "AccountToolContext[userId=" + userId + ", repository=" + repository
                + ", configVersion=" + configVersion + ", token=[REDACTED]]";
    }
}
