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

/** 一次成功 Agent 调用的完整状态快照。 */
@Getter
@Setter
@TableName(value = "chat_checkpoint", autoResultMap = true)
public class ChatCheckpointEntity extends BaseEntity {
    @TableId(type = IdType.AUTO)
    private Long checkpointId;
    private String sessionId;
    private String runId;
    @TableField(value = "model_messages", typeHandler = JsonbTypeHandler.class, jdbcType = JdbcType.OTHER)
    private String modelMessagesJson;
    @TableField(value = "pending_question", typeHandler = JsonbTypeHandler.class, jdbcType = JdbcType.OTHER,
            updateStrategy = FieldStrategy.ALWAYS)
    private String pendingToolBatchJson;
    @TableField(value = "business_data", typeHandler = JsonbTypeHandler.class, jdbcType = JdbcType.OTHER)
    private String businessDataJson;
}
