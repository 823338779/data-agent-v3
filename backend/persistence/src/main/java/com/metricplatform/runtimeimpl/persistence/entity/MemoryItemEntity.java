package com.metricplatform.runtimeimpl.persistence.entity;

import java.util.UUID;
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
public class MemoryItemEntity {
    private UUID userId;

    @TableId(type = IdType.AUTO)
    private Long pkId;
    private String id;
    private String idHash;
    @TableField(typeHandler = JacksonTypeHandler.class)
    private List<String> namespace;
    private String keyName;
    @TableField(value = "value_json", typeHandler = JacksonTypeHandler.class)
    private Map<String, Object> value;
}
