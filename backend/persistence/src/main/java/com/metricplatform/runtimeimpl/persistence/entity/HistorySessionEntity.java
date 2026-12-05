package com.metricplatform.runtimeimpl.persistence.entity;

import java.util.UUID;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

/** 历史会话及已提交的事件版本。 */
@Getter
@Setter
@TableName("ai_session")
public class HistorySessionEntity {
    private UUID userId;

    @TableId(type = IdType.INPUT)
    private String id;
    private Long eventVersion;
}
