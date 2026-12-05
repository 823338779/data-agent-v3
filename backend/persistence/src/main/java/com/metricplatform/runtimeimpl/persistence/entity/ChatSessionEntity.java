package com.metricplatform.runtimeimpl.persistence.entity;

import java.util.UUID;
import java.time.Instant;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

/** 会话标题及活动时间。 */
@Getter
@Setter
@TableName("chat_session")
public class ChatSessionEntity {
    private UUID userId;

    /** 会话标识，由客户端分配。 */
    @TableId(type = IdType.INPUT)
    private String sessionId;

    /** 从第一条提问生成的会话标题。 */
    private String title;

    /** 数据库记录的创建时间。 */
    @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private Instant createdAt;

    /** 最近一次受理提问或提交运行终态的时间。 */
    @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private Instant updatedAt;
}
