package com.dataagent.persistence.entity;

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
@TableName("chat_message")
public class HistoryMessageEntity extends BaseEntity {
    @TableId(value = "id", type = IdType.INPUT)
    private String messageId;
    private String sessionId;
    @TableField(value = "seq", insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private Long historySequence;
    @TableField("\"timestamp\"")
    private LocalDateTime occurredAt;
    private String eventType;
    private String messageType;
    @TableField("payload")
    private String messagePayloadJson;
    @TableField("metadata")
    private String eventMetadataJson;
}
