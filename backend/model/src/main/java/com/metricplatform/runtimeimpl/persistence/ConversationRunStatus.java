package com.metricplatform.runtimeimpl.persistence;

/** 单次提问在 chat_run 中的状态。枚举名称同时是数据库中的值。 */
public enum ConversationRunStatus {
    /** 已受理，仍允许追加助手消息或工具回执。 */
    RUNNING,
    /** 最终回答已提交。 */
    COMPLETED,
    /** 运行失败，已提交失败说明。 */
    FAILED,
    /** 客户端取消了本次请求。 */
    CANCELLED,
    /** 已达到模型调用次数上限。 */
    ITERATION_LIMIT,
    /** 服务冷启动时发现上次进程留下的活动运行。 */
    INTERRUPTED
}
