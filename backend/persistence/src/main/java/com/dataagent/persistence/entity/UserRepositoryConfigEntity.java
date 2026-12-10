package com.dataagent.persistence.entity;

import java.time.Instant;
import java.util.UUID;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

/** 每个账号的仓库、加密凭据和配置版本。 */
@Getter
@Setter
@TableName("user_repository_config")
public class UserRepositoryConfigEntity {
    @TableId(type = IdType.INPUT)
    private UUID userId;
    private String metricStoreRepository;
    private String giteaTokenCiphertext;
    private String platformTokenCiphertext;
    @TableField(insertStrategy = FieldStrategy.NEVER)
    private Long configVersion;

    @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private Instant createdAt;
    @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private Instant updatedAt;
    @TableLogic(value = "false", delval = "true")
    @TableField("is_deleted")
    private Boolean deleted;
    @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private Instant deletedAt;
}
