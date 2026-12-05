package com.metricplatform.runtimeimpl.persistence.entity;

import java.util.UUID;
import java.time.LocalDateTime;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

/** 历史事件中的消息正文、消息部分和运行归属。 */
@Getter
@Setter
@TableName("ai_session_event")
public class HistoryMessageEntity {
    private UUID userId;

    @TableId(type = IdType.INPUT)
    private String id;
    private String sessionId;
    @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private Long seq;
    @TableField("\"timestamp\"")
    private LocalDateTime timestamp;
    private String eventType;
    private String messageType;
    private String messageContent;
    private String payload;
    private String metadata;
}
