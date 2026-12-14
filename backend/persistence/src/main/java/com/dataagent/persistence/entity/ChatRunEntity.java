package com.dataagent.persistence.entity;

import java.time.Instant;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

/** 一次用户提问对应一次运行。 */
@Getter
@Setter
@TableName(value = "chat_run", autoResultMap = true)
public class ChatRunEntity extends BaseEntity {
    /** 本次运行的唯一 ID。 */
    @TableId(type = IdType.INPUT)
    private String runId;

    /** 运行所属的会话标识。 */
    private String sessionId;

    /** 当前 Run 已提交的最新公开进度，恢复执行仍读取主检查点。 */
    @TableField(value = "execution_plan_json", typeHandler = com.dataagent.persistence.JsonbTypeHandler.class,
            jdbcType = org.apache.ibatis.type.JdbcType.OTHER)
    private String executionPlanJson;

    /** 由工作流创建或恢复事务绑定，普通聊天为空。 */
    @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private String workflowInstanceId;

    /** 数据库生成的顺序，供同一会话的历史排序。 */
    @TableField(value = "run_no", insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private Long runSequence;

    /** 运行当前状态，取值与持久化状态枚举一致。 */
    @TableField("status")
    private String runStatus;

    /** 允许前端展示的终态说明。 */
    @TableField("note")
    private String statusNote;

    /** 运行受理的时间。 */
    @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private Instant startedAt;

    /** 进入终态的时间，运行中为空。 */
    private Instant finishedAt;
}
