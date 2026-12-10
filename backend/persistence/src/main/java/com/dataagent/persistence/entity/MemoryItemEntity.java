package com.dataagent.persistence.entity;

import java.util.List;
import java.util.Map;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import lombok.Getter;
import lombok.Setter;

/** 一个命名空间下的长期记忆。 */
@Getter
@Setter
@TableName(value = "agent_memory", autoResultMap = true)
public class MemoryItemEntity extends BaseEntity {
    @TableId(value = "pk_id", type = IdType.AUTO)
    private Long memoryItemId;
    @TableField("id")
    private String encodedMemoryKey;
    @TableField("id_hash")
    private String memoryKeyHash;
    @TableField(typeHandler = JacksonTypeHandler.class)
    private List<String> namespace;
    @TableField("key_name")
    private String memoryKey;
    @TableField(value = "value_json", typeHandler = JacksonTypeHandler.class)
    private Map<String, Object> value;
}
