package com.dataagent.model.account;

import lombok.Getter;
import lombok.experimental.Accessors;
import org.springframework.security.core.userdetails.User;

import java.util.List;
import java.util.UUID;

/** 登录身份；认证成功后由 Spring Security 擦除密码哈希。 */
@Getter
@Accessors(fluent = true)
public final class AccountPrincipal extends User {
    private final UUID userId;

    public AccountPrincipal(UUID userId, String username, String passwordHash) {
        super(username, passwordHash, List.of());
        this.userId = userId;
    }
}
