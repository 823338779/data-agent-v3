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
    @TableId(value = "instance_id", type = IdType.INPUT)
    private String workflowInstanceId;
    private String sessionId;
    @TableField("definition")
    private String workflowName;
    private Integer definitionVersion;
    private String ownerRunId;
    @TableField(value = "version", insertStrategy = FieldStrategy.NEVER)
    private Long instanceVersion;
    @TableField("status")
    private String workflowStatus;
    @TableField(value = "checkpoint", typeHandler = JsonbTypeHandler.class, jdbcType = JdbcType.OTHER)
    private String workflowSnapshotJson;
}
