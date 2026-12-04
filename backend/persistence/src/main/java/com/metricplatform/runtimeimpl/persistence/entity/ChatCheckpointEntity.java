package com.metricplatform.runtimeimpl.persistence.entity;

import java.time.Instant;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

/** 会话的工作状态及其在原始历史中的位置。 */
@Getter
@Setter
@TableName("chat_checkpoint")
public class ChatCheckpointEntity {
    @TableId(type = IdType.AUTO)
    private Long checkpointId;
    private String sessionId;
    private String runId;
    /** 快照已覆盖的最后一条历史消息在 ai_session_event 中的 seq。 */
    private Long historySeq;
    private String stateData;
    private Instant createdAt;
}
