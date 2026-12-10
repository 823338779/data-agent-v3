package com.dataagent.persistence.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.dataagent.persistence.JsonbTypeHandler;
import lombok.Getter;
import lombok.Setter;
import org.apache.ibatis.type.JdbcType;

/** 工作流实例的执行现场、版本与当前持有它的运行。 */
@Getter
@Setter
@TableName(value = "workflow_instance", autoResultMap = true)
public class WorkflowInstanceEntity extends BaseEntity {
    @TableId(type = IdType.INPUT)
    private String instanceId;
    private String sessionId;
    private String definition;
    private Integer definitionVersion;
    private String ownerRunId;
    @TableField(insertStrategy = FieldStrategy.NEVER)
    private Long version;
    private String status;
    @TableField(typeHandler = JsonbTypeHandler.class, jdbcType = JdbcType.OTHER)
    private String checkpoint;
}
