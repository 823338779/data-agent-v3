package com.dataagent.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.dataagent.persistence.UuidTypeHandler;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import org.apache.ibatis.type.JdbcType;

/** 用户创建的知识库。 */
@Getter
@Setter
@TableName(value = "knowledge_bases", autoResultMap = true)
public class KnowledgeBaseEntity extends BaseEntity {
    @TableId(value = "id", type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class, jdbcType = JdbcType.OTHER)
    private UUID id;

    private String name;
    private String description;
}
