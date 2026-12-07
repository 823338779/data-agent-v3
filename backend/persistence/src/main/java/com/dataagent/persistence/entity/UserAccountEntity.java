package com.dataagent.persistence.entity;

import java.util.UUID;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;

/** 注册账号时写入的身份和密码哈希。 */
@Getter
@TableName("user_account")
public class UserAccountEntity extends BaseEntity {
    private final String username;
    private final String passwordHash;

    public UserAccountEntity(UUID userId, String username, String passwordHash) {
        setUserId(userId);
        this.username = username;
        this.passwordHash = passwordHash;
    }
}
