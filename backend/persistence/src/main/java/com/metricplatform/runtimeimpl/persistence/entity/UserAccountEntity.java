package com.metricplatform.runtimeimpl.persistence.entity;

import java.util.UUID;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/** 注册账号时写入的身份和密码哈希。 */
@Getter
@RequiredArgsConstructor
@TableName("user_account")
public class UserAccountEntity {
    @TableId(type = IdType.INPUT)
    private final UUID userId;
    private final String username;
    private final String passwordHash;
}
