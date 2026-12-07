package com.dataagent.model.account;

import java.util.Objects;
import java.util.UUID;

/** 已认证的本地 Agent 账号，用于限定会话数据归属。 */
public record AccountIdentity(UUID userId) {
    public AccountIdentity {
        Objects.requireNonNull(userId, "账号 ID 不能为空");
    }
}
