package com.metricplatform.runtimeimpl.persistence.entity;

import java.time.Instant;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/** 一次用户提问对应一次运行。 */
@TableName("chat_run")
public class ChatRunEntity {
    /** 本次运行的唯一 ID。 */
    @TableId(type = IdType.INPUT)
    private String runId;

    /** 运行所属的会话标识。 */
    private String threadId;

    /** 数据库生成的顺序，供同一会话的历史排序。 */
    @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private Long runNo;

    /** 运行当前状态，取值与持久化状态枚举一致。 */
    private String status;

    /** 允许前端展示的终态说明。 */
    private String note;

    /** 运行受理的时间。 */
    @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private Instant startedAt;

    /** 进入终态的时间，运行中为空。 */
    private Instant finishedAt;

    public String getRunId() {
        return this.runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public String getThreadId() {
        return this.threadId;
    }

    public void setThreadId(String threadId) {
        this.threadId = threadId;
    }

    public Long getRunNo() {
        return this.runNo;
    }

    public void setRunNo(Long runNo) {
        this.runNo = runNo;
    }

    public String getStatus() {
        return this.status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getNote() {
        return this.note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public Instant getStartedAt() {
        return this.startedAt;
    }

    public void setStartedAt(Instant startedAt) {
        this.startedAt = startedAt;
    }

    public Instant getFinishedAt() {
        return this.finishedAt;
    }

    public void setFinishedAt(Instant finishedAt) {
        this.finishedAt = finishedAt;
    }

}
