package com.dataagent.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.dataagent.persistence.JsonbTypeHandler;
import com.dataagent.persistence.UuidTypeHandler;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import org.apache.ibatis.type.JdbcType;

@Getter
@Setter
@TableName(value = "user_memory", autoResultMap = true)
public class UserMemoryEntity extends BaseEntity {
    @TableId(type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class, jdbcType = JdbcType.OTHER)
    private UUID id;
    private String content;
    @TableField(value = "tags", typeHandler = JsonbTypeHandler.class, jdbcType = JdbcType.OTHER)
    private String tagsJson;
    private long version;
}
