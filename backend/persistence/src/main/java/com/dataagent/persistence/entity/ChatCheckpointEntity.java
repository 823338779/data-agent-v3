package com.dataagent.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

/** 一次成功 Agent 调用的完整状态快照。 */
@Getter
@Setter
@TableName("chat_checkpoint")
public class ChatCheckpointEntity extends BaseEntity {
    @TableId(type = IdType.AUTO)
    private Long checkpointId;
    private String sessionId;
    private String runId;
    private String modelMessages;
    private String pendingQuestion;
    private String businessData;
}
