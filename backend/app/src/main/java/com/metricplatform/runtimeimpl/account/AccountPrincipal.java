package com.metricplatform.runtimeimpl.account;

import org.springframework.security.core.userdetails.User;

import java.util.List;
import java.util.UUID;

/** 登录身份；认证成功后由 Spring Security 擦除密码哈希。 */
public final class AccountPrincipal extends User {
    private final UUID userId;

    public AccountPrincipal(UUID userId, String username, String passwordHash) {
        super(username, passwordHash, List.of());
        this.userId = userId;
    }

    public UUID userId() { return userId; }
}
