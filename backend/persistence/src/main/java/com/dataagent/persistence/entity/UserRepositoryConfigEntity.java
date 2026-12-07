package com.dataagent.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

/** 每个账号的仓库、加密凭据和配置版本。 */
@Getter
@Setter
@TableName("user_repository_config")
public class UserRepositoryConfigEntity extends BaseEntity {
    private String metricStoreRepository;
    private String giteaTokenCiphertext;
    private String platformTokenCiphertext;
    private Long configVersion;
}
