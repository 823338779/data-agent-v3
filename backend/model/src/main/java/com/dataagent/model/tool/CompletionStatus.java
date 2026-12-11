package com.dataagent.model.tool;

/** 区分回执已提交、写入失败和工具尚未执行三种终态。 */
public enum CompletionStatus {
    /** 成功或错误回执均已提交，可从会话历史读取。 */
    RECEIPT_COMMITTED,
    /** 已取得回执，但写入失败。 */
    RECEIPT_WRITE_FAILED,
    /** 请求因取消或前一回执写入失败而跳过。 */
    SKIPPED_BEFORE_EXECUTION
}
