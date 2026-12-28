package com.dataagent.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@TableName("user_ods_data_source")
public class OdsDataSourceEntity extends BaseEntity {
    @TableId(type = IdType.INPUT)
    private UUID id;
    private String name;
    private String host;
    private Integer port;
    private String schemaName;
    private String username;
    private String passwordCiphertext;
    private Long configVersion;
    private Long scopeVersion;
}
