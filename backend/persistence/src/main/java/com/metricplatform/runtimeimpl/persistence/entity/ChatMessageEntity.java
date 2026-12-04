package com.metricplatform.runtimeimpl.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

/** 持久化的用户原文、助手消息或独立工具回执。 */
@Getter
@Setter
@TableName("chat_message")
public class ChatMessageEntity {
    /** 消息行唯一标识。 */
    @TableId(value = "id", type = IdType.INPUT)
    private String messageId;

    /** 所属运行 ID。 */
    private String runId;

    /** 消息在该运行内的顺序。 */
    @TableField("message_seq")
    private int messageSequence;

    /** 消息角色：user、assistant 或 tool。 */
    private String role;

    /** 可见正文或工具结果。 */
    private String content;

    /** 对应模型轮次，用户消息为零。 */
    @TableField("iteration")
    private int modelIteration;

    /** 助手消息声明的有序工具调用列表。 */
    @TableField("calls_json")
    private String toolCallsJson;

    /** 工具回执所关联的助手消息序号。 */
    @TableField("assistant_seq")
    private Integer assistantMessageSequence;

    /** 与工具调用相同的 ID。 */
    @TableField("call_id")
    private String toolCallId;

    /** 产出该回执的工具名称。 */
    private String toolName;

    /** 工具是否实际执行成功。 */
    @TableField("success")
    private Boolean toolSucceeded;

    /** 本次工具耗时，单位为毫秒。 */
    @TableField("duration_ms")
    private Long toolDurationMs;

    /** 是否为失败或取消时保存的未封口正文。 */
    @TableField("partial")
    private boolean partialContent;
}
